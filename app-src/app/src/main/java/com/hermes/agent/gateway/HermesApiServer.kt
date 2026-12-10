package com.hermes.agent.gateway

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.hermes.agent.agent.HermesAgent
import com.hermes.agent.agent.TurnRequest
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.agent.TurnStreamEvent
import com.hermes.agent.core.SessionDao
import com.hermes.agent.cron.CronStore
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.FunctionCallDto
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry
import com.hermes.agent.providers.ToolCallDto
import com.hermes.agent.profiles.ProfileRegistry
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.tools.ApprovalGate
import com.hermes.agent.tools.ClarifyStore
import com.hermes.agent.tools.PendingClarify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Port 8642 wala OpenAI-compatible HTTP server — FINAL_PLAN Kadam 1.
 *
 * Purana roop: `gateway/platforms/api_server.py` (aiohttp). Phone par aiohttp
 * aata hi nahi tha, isiliye server chupchaap band rehta tha (HERMES_PHONE_FIT
 * §2). Yaha Ktor hai — koi Python dependency nahi, koi zero-daemon guard nahi;
 * server app ka apna hissa hai aur HermesService usey zinda rakhta hai.
 *
 * Kadam 1 ka saboot sirf itna hai: server khada ho + GET /health jawab de.
 * Baaki routes ke handler apne-apne kadam par bhare jayenge.
 *
 * Key ki jaanch (FINAL_PLAN §3b): har `/v1/` wali request par
 * `Authorization: Bearer <key>` chahiye — key Android Keystore se aati hai
 * (ServerKeyStore), config file se nahi. Galat ya missing key par server
 * 401 se saaf mana karta hai. `/health` khula hai — woh sirf zinda hone
 * ki jaanch hai, usme koi data nahi jata. Tab tak server sirf 127.0.0.1
 * par bandha hai, taaki phone ke bahar se na khule.
 */
class HermesApiServer(
    val port: Int = DEFAULT_PORT,
    private val host: String = "127.0.0.1",
    private val keyVerifier: ServerKeyVerifier,
    /** Kadam 2 — /v1/models ke liye (na ho toh khaali list hi milegi). */
    private val providerKeyStore: ProviderKeyStore? = null,
    private val providerConfigStore: ProviderConfigStore? = null,
    private val openAiClient: OpenAiClient? = null,
    /** Kadam 3 — /v1/chat/completions ke liye (na ho toh 501). */
    private val agent: HermesAgent? = null,
    /**
     * Agent der se bane — server start par poora agent/toolRegistry
     * graph NAHI banna chahiye (startup crash ki wajah). Pehle asal
     * turn par hi provider bulaya jata hai; /health bina agent ke
     * chalta hai.
     */
    private val agentProvider: () -> HermesAgent? = { agent },
    /** §6a clarify — pending sawal padhna/jawab dena (na ho toh 501). */
    private val clarifyStore: ClarifyStore? = null,
    /** §6a approval — pending anumati padhna/jawab dena (na ho toh 501). */
    private val approvalGate: ApprovalGate? = null,
    /**
     * §8 Responses — stored responses ka store (na ho toh in-memory
     * store banta hai; HermesApp file-backed store de — pending
     * wiring, tab tak restart ke paar snapshot nahi tikte).
     */
    private val responseStore: ResponseStore? = null,
    /**
     * §8 Runs — idempotency reservations ka store (na ho toh
     * in-memory store banta hai; HermesApp file-backed store de —
     * pending wiring, tab tak replay restart ke paar nahi tikta).
     */
    private val runIdempotencyStore: RunIdempotencyStore? = null,
    /**
     * §8 Sessions — SessionDB ka DAO (na ho toh sessions routes 503
     * dete hain; HermesApp `sessionDb.sessionDao()` de — pending
     * wiring).
     */
    private val sessionDao: SessionDao? = null,
    /**
     * §8 Skills/Jobs — SkillManager + CronStore (na ho toh /v1/skills
     * aur /api/jobs 501 dete hain; HermesApp apne lazy instance de —
     * pending wiring).
     */
    private val skillManager: SkillManager? = null,
    private val cronStore: CronStore? = null,
    /**
     * §8 Multiplex — ek server, kai profiles (na ho toh `/p/<profile>/`
     * band rehta hai, aaj ka vyavhaar; HermesApp
     * `MultiplexProfiles.fromRegistry(...)` de — pending wiring).
     */
    private val multiplex: MultiplexProfiles? = null,
    /**
     * §8 Hosted rooms — RoomLink room-member routes (na ho toh
     * `/v1/room-members/...` 501 dete hain; HermesApp secret + store +
     * install id + catalog source se `RoomMemberRoutes` bana kar de —
     * pending wiring).
     */
    private val roomMemberRoutes: RoomMemberRoutes? = null
) {
    private var engine: ApplicationEngine? = null
    /** §8 Runs — background runs ka handler (start() me banta hai). */
    private var runsHandler: RunsHandler? = null
    /** §8 Sessions — sessions CRUD ka handler (start() me banta hai). */
    private var sessionsHandler: SessionsHandler? = null
    /** §8 Skills/Jobs — skills list + cron jobs ka handler (start() me banta hai). */
    private var skillsJobsHandler: SkillsJobsHandler? = null

    val isRunning: Boolean
        get() = engine != null

    fun start() {
        if (engine != null) return
        // Key pehle se bani ho — warna pehla /v1/* call bina wajah 401 payega.
        keyVerifier.ensureKeyExists()
        if (runsHandler == null) {
            // §8 Hosted rooms — runs handler ko dispatch normalizer
            // tabhi do jab room routes jude hon (warna null = aaj jaisa).
            runsHandler = RunsHandler(
                agent, responseStore, approvalGate, runIdempotencyStore,
                roomDispatch = roomMemberRoutes,
                agentProvider = agentProvider
            )
        }
        if (sessionsHandler == null) {
            sessionsHandler = SessionsHandler(sessionDao)
        }
        if (skillsJobsHandler == null) {
            skillsJobsHandler = SkillsJobsHandler(skillManager, cronStore)
        }
        engine = embeddedServer(CIO, port = port, host = host) {
            hermesModule(keyVerifier, providerKeyStore, providerConfigStore, openAiClient, agent, clarifyStore, approvalGate, responseStore, runsHandler, sessionsHandler, sessionDao, skillsJobsHandler, skillManager, cronStore, multiplex, roomMemberRoutes, agentProvider = agentProvider)
        }.start(wait = false)
    }

    fun stop() {
        // §8 Runs — live runs ko pehle `interrupted` mark karo.
        runsHandler?.shutdown()
        engine?.stop(500, 1_000)
        engine = null
    }

    companion object {
        /** Purane api_server.py ka DEFAULT_PORT — wahi rakha hai (notes/gateway §2). */
        const val DEFAULT_PORT = 8642
    }
}

// ---------------------------------------------------------------------------
// Jawab ke roop (OpenAI-andaaz JSON)
// ---------------------------------------------------------------------------

@Serializable
data class HealthResponse(
    val status: String,
    val service: String,
    val port: Int
)

@Serializable
data class ModelInfo(val id: String, val `object`: String = "model")

@Serializable
data class ModelsResponse(val `object`: String = "list", val data: List<ModelInfo>)

/**
 * /v1/providers ka jawab — provider discovery ki report
 * (PARITY_LIST §5, 🚫 #3 ka Android roop). Koi key isme nahi
 * hoti; sirf pehchan, srot aur fallback models.
 */
@Serializable
data class ProviderInfo(
    val id: String,
    val `object`: String = "provider",
    @SerialName("display_name") val displayName: String,
    val aliases: List<String>,
    val source: String,
    @SerialName("default_base_url") val defaultBaseUrl: String,
    @SerialName("requires_user_base_url") val requiresUserBaseUrl: Boolean,
    @SerialName("fallback_models") val fallbackModels: List<String>
)

@Serializable
data class ProvidersResponse(val `object`: String = "list", val data: List<ProviderInfo>)

/**
 * /v1/clarify/pending ka jawab — intezaar karte sawal
 * (PARITY_LIST §6a, `clarify` tool ka surface roop). `choices`
 * saja hua roop hai (UI yahi dikhaye, 'Other' wali kataar woh
 * khud jodti hai — asal niyam); `choicesOffered` nange labels.
 */
@Serializable
data class ClarifyQuestionInfo(
    val qid: String,
    val question: String,
    val choices: List<String>? = null,
    @SerialName("choices_offered") val choicesOffered: List<String>? = null,
    @SerialName("multi_select") val multiSelect: Boolean = false
)

@Serializable
data class PendingClarifyInfo(
    val id: String,
    val `object`: String = "clarify",
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("created_at") val createdAt: Long,
    val questions: List<ClarifyQuestionInfo>
)

@Serializable
data class ClarifyPendingResponse(val `object`: String = "list", val data: List<PendingClarifyInfo>)

/** Jawab/cancel ka chhota ack — mila toh ok:true. */
@Serializable
data class ClarifyAck(val ok: Boolean)

/**
 * /v1/approvals/pending ka ek item — intezaar karti anumati
 * (PARITY_LIST §6a, gateway approval wait ka surface roop).
 * `smart_denied` ho toh UI sirf once/deny dikhaye (owner override
 * — kuch persist nahi hota); warna once/session/always/deny.
 */
@Serializable
data class PendingApprovalInfo(
    val id: String,
    val `object`: String = "approval",
    @SerialName("tool_name") val toolName: String,
    val summary: String,
    @SerialName("session_id") val sessionId: String,
    val command: String? = null,
    val description: String? = null,
    @SerialName("pattern_key") val patternKey: String = "",
    @SerialName("smart_denied") val smartDenied: Boolean = false,
    @SerialName("allow_persist_choices") val allowPersistChoices: Boolean = true,
    @SerialName("created_at") val createdAt: Long
)

@Serializable
data class ApprovalsPendingResponse(val `object`: String = "list", val data: List<PendingApprovalInfo>)

@Serializable
data class ErrorBody(val message: String, val type: String)

@Serializable
data class ErrorResponse(val error: ErrorBody)

/** /v1/chat/completions ka OpenAI-andaaz jawab (Kadam 3). */
@Serializable
data class ChatCompletionsResponse(
    val id: String,
    val `object`: String = "chat.completion",
    val created: Long,
    val model: String,
    val choices: List<ChatChoiceResponse>,
    val usage: ChatUsageResponse? = null
)

@Serializable
data class ChatChoiceResponse(
    val index: Int = 0,
    val message: ChatMessageDto,
    @SerialName("finish_reason") val finishReason: String
)

@Serializable
data class ChatUsageResponse(
    @SerialName("prompt_tokens") val promptTokens: Long,
    @SerialName("completion_tokens") val completionTokens: Long,
    @SerialName("total_tokens") val totalTokens: Long
)

/**
 * /v1/chat/completions `stream:true` ka ek SSE chunk (§1 + §8
 * streaming — OpenAI-andaaz `chat.completion.chunk`). `delta` me
 * role/content/tool_calls — pehle chunk se hi role aata hai.
 */
@Serializable
data class ChatCompletionsChunk(
    val id: String,
    val `object`: String = "chat.completion.chunk",
    val created: Long,
    val model: String,
    val choices: List<ChatChunkChoice>,
    val usage: ChatUsageResponse? = null
)

@Serializable
data class ChatChunkChoice(
    val index: Int = 0,
    val delta: ChatMessageDto,
    @SerialName("finish_reason") val finishReason: String? = null
)

// ---------------------------------------------------------------------------
// Routes — list asal api_server.py ke _CAPABILITY_ENDPOINTS se pakki hai
// (notes/gateway §2). Kadam 1 me sirf /health asal hai.
// ---------------------------------------------------------------------------

fun Application.hermesModule(
    keyVerifier: ServerKeyVerifier,
    providerKeyStore: ProviderKeyStore? = null,
    providerConfigStore: ProviderConfigStore? = null,
    openAiClient: OpenAiClient? = null,
    agent: HermesAgent? = null,
    clarifyStore: ClarifyStore? = null,
    approvalGate: ApprovalGate? = null,
    responseStore: ResponseStore? = null,
    runsHandler: RunsHandler? = null,
    sessionsHandler: SessionsHandler? = null,
    sessionDao: SessionDao? = null,
    skillsJobsHandler: SkillsJobsHandler? = null,
    skillManager: SkillManager? = null,
    cronStore: CronStore? = null,
    multiplex: MultiplexProfiles? = null,
    roomMemberRoutes: RoomMemberRoutes? = null,
    /** Agent der se bane — sirf asal turn par bulaya jata hai. */
    agentProvider: () -> HermesAgent? = { agent }
) {
    install(ContentNegotiation) { json() }

    // §8 Multiplex + key ki jaanch — routing se pehle.
    // Asal api_server.py ki tarah: profile-prefix middleware sabse
    // pehle, phir auth (header `Authorization: Bearer <key>`).
    // Multiplex na ho toh aaj ka vyavhaar bilkul waisa hi rehta hai.
    intercept(ApplicationCallPipeline.Call) {
        val path = call.request.path()
        val resolved = multiplex?.resolveRequestProfile(path) ?: ResolvedProfile.Default
        if (resolved is ResolvedProfile.Rejected) {
            // Anjaana prefix — fail closed, 404 (asal ka sandesh shabd-shah).
            call.respond(
                HttpStatusCode.NotFound,
                buildJsonObject { put("error", UNKNOWN_PROFILE_MESSAGE) }
            )
            finish()
        }
        val requestProfile = resolved.profileName
        call.attributes.put(RequestProfileKey, requestProfile)
        // Auth prefix-hataye raste par hoti hai — `/p/x/v1/models`
        // bhi key mangta hai, `/p/x/health` khula rehta hai (asal jaisa).
        val scopedPath = multiplex?.stripProfilePrefix(path) ?: path
        // §8 Hosted rooms — RoomLink grant auth (asal `_uses_room_run_auth`
        // + `_admit_api_agent_request`): `/v1/runs` par ya room-member
        // grant endpoints par `Authorization: HermesRoom <token>` ho toh
        // server-key jaanch chhod do — grant ki jaanch handler karta hai
        // (galat grant par 401 `invalid_room_grant` wahi se aata hai).
        // Room routes jude hi na hon toh aaj ka vyavhaar (key hi chahiye).
        val authHeader = call.request.header(HttpHeaders.Authorization) ?: ""
        val isRoomGrantAuth = roomMemberRoutes != null &&
            authHeader.startsWith("HermesRoom ", ignoreCase = true) &&
            (scopedPath == "/v1/runs" ||
                scopedPath == "/v1/room-members/capabilities" ||
                scopedPath == "/v1/room-members/grants/refresh" ||
                scopedPath == "/v1/room-members/grants/revoke")
        if (!isRoomGrantAuth && (scopedPath.startsWith("/v1/") || scopedPath.startsWith("/api/"))) {
            val provided = call.request.header(HttpHeaders.Authorization)
                ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                ?.substring(7)
            val ok = if (multiplex == null) {
                keyVerifier.verify(provided)
            } else {
                // Profile-scoped key (asal `_expected_api_key`): naam
                // wale profile ki key na ho toh 401 — owner ki key
                // kabhi inherit nahi hoti (fail closed).
                val expected = multiplex.keyResolver?.expectedKey(requestProfile)
                when {
                    expected != null -> verifyBearerToken(provided, expected)
                    requestProfile != ProfileRegistry.DEFAULT_PROFILE -> false
                    else -> keyVerifier.verify(provided)
                }
            }
            if (!ok) {
                call.respond(
                    HttpStatusCode.Unauthorized,
                    ErrorResponse(
                        ErrorBody(
                            message = "Galat ya missing API key — sahi Bearer key ke saath dobara bulao.",
                            type = "invalid_api_key"
                        )
                    )
                )
                finish()
            }
        }
    }

    routing {
        /** Kadam 1 — asal handler. Server zinda hai toh yahi saboot hai. */
        get("/health") {
            call.respond(
                HealthResponse(
                    status = "ok",
                    service = "hermes-agent",
                    port = HermesApiServer.DEFAULT_PORT
                )
            )
        }

        /**
         * §8 capabilities — bahari UI ko server ki suvidhaon ki list
         * (asal `_handle_capabilities` ka Android roop). Har flag
         * server ke sach ke hisaab se hai — jo abhi nahi bana woh
         * false hai (details `gateway/Capabilities.kt` me).
         */
        get("/v1/capabilities") {
            call.respond(
                buildCapabilitiesPayload(
                    model = providerConfigStore?.getSelectedModel() ?: "",
                    authRequired = true,
                    cors = false
                )
            )
        }

        /**
         * Kadam 2 — provider registry se asal model list.
         * - Provider chuna ho: uski live list (Keystore wali key se, 8s
         *   timeout); na mile toh us profile ki fallback list.
         * - Koi provider chuna na ho: saare profiles ki fallback lists
         *   (FreeLLMAPI ki 15 flagship models) — bina key, bina network.
         */
        get("/v1/models") {
            val ids = resolveModelIds(providerKeyStore, providerConfigStore, openAiClient)
            call.respond(ModelsResponse(data = ids.map { ModelInfo(it) }))
        }

        /**
         * Provider discovery — PARITY_LIST §5 (🚫 #3 ka Android roop).
         * Asal Python me discovery `plugins/model-providers/` folders
         * scan karke registry bharti hai aur picker wahi list dikhata
         * hai; yaha registry compile-time hai aur `discover()` usi
         * scan ka roop hai — yeh route usi ka natija deta hai: saare
         * profiles, unke alias, srot aur fallback models. Koi key ya
         * default chunav isme nahi hai.
         */
        get("/v1/providers") {
            val descriptors = ProviderRegistry.discover()
            call.respond(
                ProvidersResponse(
                    data = descriptors.map { d ->
                        ProviderInfo(
                            id = d.id,
                            displayName = d.displayName,
                            aliases = d.aliases,
                            source = d.source,
                            defaultBaseUrl = d.defaultBaseUrl,
                            requiresUserBaseUrl = d.requiresUserBaseUrl,
                            fallbackModels = d.fallbackModels
                        )
                    }
                )
            )
        }

        /**
         * §6a clarify — pending sawal padhna (asal gateway ka
         * `clarify_gateway` pending store). Agent `clarify` tool se
         * sawal pooch kar intezaar karta hai; koi bhi surface (aage
         * chal kar chat dialog, abhi API client) yaha se sawal padh
         * kar jawab bhej sakta hai. WAITING_UI: chat screen ka
         * dialog abhi nahi bana.
         */
        get("/v1/clarify/pending") {
            handleClarifyPending(call, clarifyStore)
        }

        /**
         * §6a clarify — pending sawal ka jawab. Body:
         * `{"answers": {"q0": "jaw" | ["a","b"] | null}}`
         * (null = sawal chhoda/skipped; multi-select par list).
         * Jawab milte hi intezaar karta tool natija bana kar aage
         * badhta hai (outcome `submitted`).
         */
        post("/v1/clarify/{id}/answer") {
            handleClarifyAnswer(call, clarifyStore)
        }

        /**
         * §6a clarify — pending sawal ko radd karna. Tool ka
         * intezaar outcome `cancelled` ke saath khatm hota hai.
         */
        post("/v1/clarify/{id}/cancel") {
            handleClarifyCancel(call, clarifyStore)
        }

        /**
         * §6a approval — pending anumati padhna (asal gateway ka
         * `list_gateway_approvals` + pending store). Agent khatarnak
         * kaam se pehle yaha anumati daal kar intezaar karta hai; koi
         * bhi surface (chat dialog, API client) yaha se padh kar
         * jawab bhej sakta hai.
         */
        get("/v1/approvals/pending") {
            handleApprovalPending(call, approvalGate)
        }

        /**
         * §6a approval — pending anumati ka jawab. Body:
         * `{"choice": "once"|"session"|"always"|"deny", "reason": "..."}`
         * (`reason` sirf deny ke saath — agent adapt kar sake).
         * Jawab milte hi intezaar karta tool aage badhta hai.
         */
        post("/v1/approvals/{id}/answer") {
            handleApprovalAnswer(call, approvalGate)
        }

        /**
         * §6a approval — pending anumati wapas lena. Withdrawal hai,
         * user deny nahi — intezaar karta tool `cancelled` ke saath
         * khatm hota hai. Body: `{"cause": "..."}` (optional).
         */
        post("/v1/approvals/{id}/cancel") {
            handleApprovalCancel(call, approvalGate)
        }

        /**
         * §8 Approval SSE — gateway par approval ka intezaar. Asal me
         * koi alag `/v1/approvals/sse` nahi hai (asal `approval.request`
         * events run/chat ke SSE stream ke andar aate hain) — yeh route
         * wahi events gateway-bhar ke liye deta hai; handler
         * `gateway/ApprovalsRoutes.kt` me hai (ApprovalGate ke
         * pendingRequests flow se live stream). Jawab upar wale
         * `/v1/approvals/{id}/answer` se hota hai. Loop ke do duplicate
         * stub blocks (ApprovalEvent/StreamResponse — aise types kabhi
         * the hi nahi) hataye, ek asal route se badle.
         */
        val approvalsSseHandlerRef = ApprovalsSseHandler(approvalGate)
        get("/v1/approvals/sse") {
            approvalsSseHandlerRef.handleApprovalsSse(call)
        }

        /**
         * Kadam 3 — agent loop se asal chat round-trip
         * (turn context → model call → tool round → finalize).
         * Key ki jaanch is route par pehle se lagi hai (upar intercept).
         *
         * Body: OpenAI-andaaz — `model` (optional, precedence me sabse
         * upar), `messages` (aakhri user message liya jata hai; purani
         * baat SessionDB se aati hai), `session_id` (optional — na ho
         * toh naya session; header `X-Hermes-Session-Id` bhi chalega),
         * `stream` (true ho toh SSE chunks + `[DONE]`; false ho toh ek
         * JSON jawab — §1 + §8 streaming).
         */
        post("/v1/chat/completions") {
            val resolvedAgent = try {
                agentProvider()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                call.respond(
                    HttpStatusCode.InternalServerError,
                    ErrorResponse(
                        ErrorBody(
                            message = "Agent taiyaar nahi ho saka: ${e.javaClass.name}: ${e.message ?: ""}",
                            type = "server_error"
                        )
                    )
                )
                return@post
            }
            handleChatCompletions(call, resolvedAgent)
        }

        /**
         * §8 Responses — POST /v1/responses (OpenAI Responses API).
         * Asal `api_server_openai_routes.py` ka `_handle_responses`:
         * input (string ya list), instructions (system prompt
         * override), previous_response_id / conversation chaining,
         * store (default true), stream (default false). Turn wahi
         * agent loop chalata hai jo chat route chalata hai.
         * Handler `gateway/ResponsesRoutes.kt` me hai.
         */
        val responsesHandler = ResponsesHandler(agent, responseStore, agentProvider = agentProvider)
        post("/v1/responses") {
            responsesHandler.handleCreate(call)
        }

        /** §8 Responses — GET /v1/responses/{id} (stored response). */
        get("/v1/responses/{id}") {
            responsesHandler.handleGet(call)
        }

        /** §8 Responses — DELETE /v1/responses/{id} (stored response hatao). */
        delete("/v1/responses/{id}") {
            responsesHandler.handleDelete(call)
        }

        /**
         * §8 Runs — POST /v1/runs (lambe kaam: admit + background turn).
         * Asal `api_server_runs.py` ka `_handle_runs`: input,
         * instructions, previous_response_id / conversation_history
         * chaining, session_id, Idempotency-Key (replay/conflict),
         * concurrency cap. 202 + run_id turant; turn background me.
         * Handler `gateway/RunsRoutes.kt` me hai.
         */
        val runsHandlerRef = runsHandler ?: RunsHandler(agent, responseStore, approvalGate, null, agentProvider = agentProvider)
        post("/v1/runs") {
            runsHandlerRef.handleCreate(call)
        }

        /** §8 Runs — GET /v1/runs/{run_id} (pollable run status). */
        get("/v1/runs/{run_id}") {
            runsHandlerRef.handleGet(call)
        }

        /** §8 Runs — GET /v1/runs/{run_id}/events (SSE stream). */
        get("/v1/runs/{run_id}/events") {
            runsHandlerRef.handleEvents(call)
        }

        /** §8 Runs — POST /v1/runs/{run_id}/approval (pending approval resolve karo). */
        post("/v1/runs/{run_id}/approval") {
            runsHandlerRef.handleApproval(call)
        }

        /** §8 Runs — POST /v1/runs/{run_id}/steer (chal rahe turn me guidance daalo). */
        post("/v1/runs/{run_id}/steer") {
            runsHandlerRef.handleSteer(call)
        }

        /** §8 Runs — POST /v1/runs/{run_id}/stop (chal raha turn roko). */
        post("/v1/runs/{run_id}/stop") {
            runsHandlerRef.handleStop(call)
        }

        /**
         * `/api/sessions` ka poora HTTP CRUD — session banana, padhna,
         * update karna, nikalna, messages aur fork (PARITY_LIST §8).
         * Asal `api_server.py` ke `_handle_list/create/get/patch/
         * delete_session`, `_handle_session_messages` aur
         * `_handle_fork_session` ka Android roop — handler
         * `gateway/SessionsRoutes.kt` me hai. Loop ke do duplicate
         * `not_implemented` stub the — ek ko asal wiring se badla,
         * doosra hataya (dono ek hi route the).
         */
        val sessionsHandlerRef = sessionsHandler ?: SessionsHandler(sessionDao)
        route("/api/sessions") {
            get {
                sessionsHandlerRef.handleList(call)
            }
            post {
                sessionsHandlerRef.handleCreate(call)
            }
            get("/{session_id}") {
                sessionsHandlerRef.handleGet(call)
            }
            patch("/{session_id}") {
                sessionsHandlerRef.handlePatch(call)
            }
            delete("/{session_id}") {
                sessionsHandlerRef.handleDelete(call)
            }
            get("/{session_id}/messages") {
                sessionsHandlerRef.handleMessages(call)
            }
            post("/{session_id}/fork") {
                sessionsHandlerRef.handleFork(call)
            }
        }

        /**
         * `/v1/skills` aur `/api/jobs` wale HTTP routes — skills list
         * (asal `_handle_skills`) aur cron jobs ka poora CRUD (asal
         * `_handle_list/create/get/update/delete/pause/resume/run_job`);
         * handler `gateway/SkillsJobsRoutes.kt` me hai. Asal me
         * `/v1/skills` par sirf GET hai — POST ka loop wala stub
         * hataya (skill install `skill_manage` tool / Skills Hub se
         * hota hai). Loop ka doosra duplicate skills block bhi hataya
         * (sessions wali misaal jaisa — ek hi route do baar nahi).
         */
        val skillsJobsHandlerRef = skillsJobsHandler ?: SkillsJobsHandler(skillManager, cronStore)
        route("/v1/skills") {
            get {
                skillsJobsHandlerRef.handleListSkills(call)
            }
        }

        route("/api/jobs") {
            get {
                skillsJobsHandlerRef.handleListJobs(call)
            }
            post {
                skillsJobsHandlerRef.handleCreateJob(call)
            }
            get("/{job_id}") {
                skillsJobsHandlerRef.handleGetJob(call)
            }
            patch("/{job_id}") {
                skillsJobsHandlerRef.handlePatchJob(call)
            }
            delete("/{job_id}") {
                skillsJobsHandlerRef.handleDeleteJob(call)
            }
            post("/{job_id}/pause") {
                skillsJobsHandlerRef.handlePauseJob(call)
            }
            post("/{job_id}/resume") {
                skillsJobsHandlerRef.handleResumeJob(call)
            }
            post("/{job_id}/run") {
                skillsJobsHandlerRef.handleRunJob(call)
            }
        }

        /**
         * §8 Hosted rooms — RoomLink room-member routes (asal
         * `gateway/platforms/api_server_room_grants.py`, route table
         * `api_server.py:1762`). `/v1/rooms` naam ka endpoint asal
         * me nahi hai — chaar yahi hain. Handler
         * `gateway/RoomMemberRoutes.kt` me hai; na juda ho toh 501
         * (skills/jobs wali shaili). Invitation par server key
         * (interceptor jaanch chuka hai); baaki teenon par HermesRoom
         * grant (interceptor us scheme ko jaane deta hai).
         */
        val roomMemberRoutesRef = roomMemberRoutes
        route("/v1/room-members") {
            post("/invitations") {
                if (roomMemberRoutesRef == null) {
                    call.respond(
                        HttpStatusCode.NotImplemented,
                        ErrorResponse(
                            ErrorBody(
                                "Room members abhi nahi bane — room routes nahi jude.",
                                "not_implemented"
                            )
                        )
                    )
                } else {
                    roomMemberRoutesRef.handleInvitation(call)
                }
            }
            get("/capabilities") {
                if (roomMemberRoutesRef == null) {
                    call.respond(
                        HttpStatusCode.NotImplemented,
                        ErrorResponse(
                            ErrorBody(
                                "Room members abhi nahi bane — room routes nahi jude.",
                                "not_implemented"
                            )
                        )
                    )
                } else {
                    roomMemberRoutesRef.handleCapabilities(call)
                }
            }
            post("/grants/refresh") {
                if (roomMemberRoutesRef == null) {
                    call.respond(
                        HttpStatusCode.NotImplemented,
                        ErrorResponse(
                            ErrorBody(
                                "Room members abhi nahi bane — room routes nahi jude.",
                                "not_implemented"
                            )
                        )
                    )
                } else {
                    roomMemberRoutesRef.handleGrantRefresh(call)
                }
            }
            post("/grants/revoke") {
                if (roomMemberRoutesRef == null) {
                    call.respond(
                        HttpStatusCode.NotImplemented,
                        ErrorResponse(
                            ErrorBody(
                                "Room members abhi nahi bane — room routes nahi jude.",
                                "not_implemented"
                            )
                        )
                    )
                } else {
                    roomMemberRoutesRef.handleGrantRevoke(call)
                }
            }
        }

        /**
         * `/v1/multiplex` wala rasta — alag-alag profiles ke liye alag routes.
         * Har profile ka अपना setup aur configuration.
         */
        route("/v1/multiplex") {
            get {
                call.respond(
                    ProvidersResponse(
                        data = ProviderRegistry.discover().map { d ->
                            ProviderInfo(
                                id = d.id,
                                displayName = d.displayName,
                                aliases = d.aliases,
                                source = d.source,
                                defaultBaseUrl = d.defaultBaseUrl,
                                requiresUserBaseUrl = false,
                                fallbackModels = d.fallbackModels
                            )
                        }
                    )
                )
            }
        }

        /**
         * §8 Multiplex mirrors — asal api_server.py: har native route
         * `/p/<profile>/...` par bhi milta hai (ek hi listener, kai
         * profiles). Prefix interceptor upar profile suljha chuka hai
         * aur key bhi usi profile ki jaanch chuka hai; yaha sirf wahi
         * handler dobara lagte hain — naya logic nahi, nanga route aur
         * mirror ek hi function bulate hain. `route("/p/{profile}")`
         * seedha isi routing block ka bachcha hai (doosra `routing`
         * block nahi — Ktor me `routing` Application par lagta hai,
         * Route ke andar nahi). Catch-all sabse aakhir me: kisi
         * adapter ke paas path nahi toh 404, kabhi default ka adapter
         * nahi (asal `_handle_profile_ingress`).
         *
         * `/v1/multiplex` stub isme nahi hai — woh asal ka route hai
         * hi nahi (pehle se maujood placeholder, alag faisla).
         */
        if (multiplex != null) {
            val sharedIngress = multiplex.sharedIngress
            route("/p/{profile}") {
                    get("/health") {
                        call.respond(
                            HealthResponse(
                                status = "ok",
                                service = "hermes-agent",
                                port = HermesApiServer.DEFAULT_PORT
                            )
                        )
                    }
                    get("/v1/capabilities") {
                        call.respond(
                            buildCapabilitiesPayload(
                                model = providerConfigStore?.getSelectedModel() ?: "",
                                authRequired = true,
                                cors = false
                            )
                        )
                    }
                    get("/v1/models") {
                        val ids = resolveModelIds(providerKeyStore, providerConfigStore, openAiClient)
                        call.respond(ModelsResponse(data = ids.map { ModelInfo(it) }))
                    }
                    get("/v1/providers") {
                        val descriptors = ProviderRegistry.discover()
                        call.respond(
                            ProvidersResponse(
                                data = descriptors.map { d ->
                                    ProviderInfo(
                                        id = d.id,
                                        displayName = d.displayName,
                                        aliases = d.aliases,
                                        source = d.source,
                                        defaultBaseUrl = d.defaultBaseUrl,
                                        requiresUserBaseUrl = d.requiresUserBaseUrl,
                                        fallbackModels = d.fallbackModels
                                    )
                                }
                            )
                        )
                    }
                    get("/v1/clarify/pending") { handleClarifyPending(call, clarifyStore) }
                    post("/v1/clarify/{id}/answer") { handleClarifyAnswer(call, clarifyStore) }
                    post("/v1/clarify/{id}/cancel") { handleClarifyCancel(call, clarifyStore) }
                    get("/v1/approvals/pending") { handleApprovalPending(call, approvalGate) }
                    post("/v1/approvals/{id}/answer") { handleApprovalAnswer(call, approvalGate) }
                    post("/v1/approvals/{id}/cancel") { handleApprovalCancel(call, approvalGate) }
                    get("/v1/approvals/sse") {
                        approvalsSseHandlerRef.handleApprovalsSse(call)
                    }
                    post("/v1/chat/completions") {
                        val resolvedAgent = try {
                            agentProvider()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            call.respond(
                                HttpStatusCode.InternalServerError,
                                ErrorResponse(
                                    ErrorBody(
                                        message = "Agent taiyaar nahi ho saka: ${e.javaClass.name}: ${e.message ?: ""}",
                                        type = "server_error"
                                    )
                                )
                            )
                            return@post
                        }
                        handleChatCompletions(call, resolvedAgent)
                    }
                    post("/v1/responses") { responsesHandler.handleCreate(call) }
                    get("/v1/responses/{id}") { responsesHandler.handleGet(call) }
                    delete("/v1/responses/{id}") { responsesHandler.handleDelete(call) }
                    post("/v1/runs") { runsHandlerRef.handleCreate(call) }
                    get("/v1/runs/{run_id}") { runsHandlerRef.handleGet(call) }
                    get("/v1/runs/{run_id}/events") { runsHandlerRef.handleEvents(call) }
                    post("/v1/runs/{run_id}/approval") { runsHandlerRef.handleApproval(call) }
                    post("/v1/runs/{run_id}/steer") { runsHandlerRef.handleSteer(call) }
                    post("/v1/runs/{run_id}/stop") { runsHandlerRef.handleStop(call) }
                    route("/api/sessions") {
                        get { sessionsHandlerRef.handleList(call) }
                        post { sessionsHandlerRef.handleCreate(call) }
                        get("/{session_id}") { sessionsHandlerRef.handleGet(call) }
                        patch("/{session_id}") { sessionsHandlerRef.handlePatch(call) }
                        delete("/{session_id}") { sessionsHandlerRef.handleDelete(call) }
                        get("/{session_id}/messages") { sessionsHandlerRef.handleMessages(call) }
                        post("/{session_id}/fork") { sessionsHandlerRef.handleFork(call) }
                    }
                    route("/v1/skills") {
                        get { skillsJobsHandlerRef.handleListSkills(call) }
                    }
                    route("/api/jobs") {
                        get { skillsJobsHandlerRef.handleListJobs(call) }
                        post { skillsJobsHandlerRef.handleCreateJob(call) }
                        get("/{job_id}") { skillsJobsHandlerRef.handleGetJob(call) }
                        patch("/{job_id}") { skillsJobsHandlerRef.handlePatchJob(call) }
                        delete("/{job_id}") { skillsJobsHandlerRef.handleDeleteJob(call) }
                        post("/{job_id}/pause") { skillsJobsHandlerRef.handlePauseJob(call) }
                        post("/{job_id}/resume") { skillsJobsHandlerRef.handleResumeJob(call) }
                        post("/{job_id}/run") { skillsJobsHandlerRef.handleRunJob(call) }
                    }
                    route("/v1/room-members") {
                        post("/invitations") {
                            if (roomMemberRoutesRef == null) {
                                call.respond(
                                    HttpStatusCode.NotImplemented,
                                    ErrorResponse(
                                        ErrorBody(
                                            "Room members abhi nahi bane — room routes nahi jude.",
                                            "not_implemented"
                                        )
                                    )
                                )
                            } else {
                                roomMemberRoutesRef.handleInvitation(call)
                            }
                        }
                        get("/capabilities") {
                            if (roomMemberRoutesRef == null) {
                                call.respond(
                                    HttpStatusCode.NotImplemented,
                                    ErrorResponse(
                                        ErrorBody(
                                            "Room members abhi nahi bane — room routes nahi jude.",
                                            "not_implemented"
                                        )
                                    )
                                )
                            } else {
                                roomMemberRoutesRef.handleCapabilities(call)
                            }
                        }
                        post("/grants/refresh") {
                            if (roomMemberRoutesRef == null) {
                                call.respond(
                                    HttpStatusCode.NotImplemented,
                                    ErrorResponse(
                                        ErrorBody(
                                            "Room members abhi nahi bane — room routes nahi jude.",
                                            "not_implemented"
                                        )
                                    )
                                )
                            } else {
                                roomMemberRoutesRef.handleGrantRefresh(call)
                            }
                        }
                        post("/grants/revoke") {
                            if (roomMemberRoutesRef == null) {
                                call.respond(
                                    HttpStatusCode.NotImplemented,
                                    ErrorResponse(
                                        ErrorBody(
                                            "Room members abhi nahi bane — room routes nahi jude.",
                                            "not_implemented"
                                        )
                                    )
                                )
                            } else {
                                roomMemberRoutesRef.handleGrantRevoke(call)
                            }
                        }
                    }
                    // Catch-all sabse aakhir me (asal: native mirrors ke
                    // baad register hota hai) — secondary profile ke
                    // shared-listener adapter ko forward karo, warna 404.
                    route("{tail...}") {
                        handle {
                            val profile = call.requestProfile()
                            val tail = call.parameters["tail"].orEmpty()
                            when (val result = sharedIngress.dispatch(profile, tail)) {
                                is SharedIngressResult.Served -> result.adapter.handle(call)
                                SharedIngressResult.UnknownProfile -> call.respond(
                                    HttpStatusCode.NotFound,
                                    buildJsonObject { put("error", UNKNOWN_PROFILE_MESSAGE) }
                                )
                                SharedIngressResult.NoAdapter -> call.respond(
                                    HttpStatusCode.NotFound,
                                    buildJsonObject { put("error", NO_ADAPTER_MESSAGE) }
                                )
                            }
                        }
                    }
                }
        }

    }
}

/** Pending clarify ka API roop — store ki entry se seedha. */
private fun PendingClarify.toInfo(): PendingClarifyInfo = PendingClarifyInfo(
    id = id,
    sessionId = sessionId,
    createdAt = createdAtMs,
    questions = questions.map { q ->
        ClarifyQuestionInfo(
            qid = q.qid,
            question = q.question,
            choices = q.choices,
            choicesOffered = q.choicesOffered,
            multiSelect = q.multiSelect
        )
    }
)

/**
 * /v1/models ke liye model ids — Kadam 2 ki fetch_models fallback-soch.
 * Provider chuna ho toh live list (na mile toh uski fallback); koi
 * provider chuna na ho toh saare profiles ki fallback lists, dedup karke.
 */
private val lenientJson = Json { ignoreUnknownKeys = true }

private suspend fun resolveModelIds(
    providerKeyStore: ProviderKeyStore?,
    providerConfigStore: ProviderConfigStore?,
    openAiClient: OpenAiClient?
): List<String> {
    val selectedId = providerConfigStore?.getSelectedProviderId()
    val profile = selectedId?.let { ProviderRegistry.find(it) }
    if (profile != null && providerKeyStore != null &&
        providerConfigStore != null && openAiClient != null
    ) {
        val baseUrl = providerConfigStore.resolveBaseUrl(profile)
        val live = try {
            profile.fetchModels(openAiClient, providerKeyStore.getApiKey(profile.id), baseUrl)
        } catch (e: Exception) {
            null // Network/timeout — fallback list hi sahi.
        }
        if (!live.isNullOrEmpty()) return live
        return profile.fallbackModels
    }
    return ProviderRegistry.all().flatMap { it.fallbackModels }.distinct()
}

/**
 * Kadam 3 — agent loop se asal chat round-trip (turn context -> model
 * call -> tool round -> finalize). Nanga route aur `/p/<profile>/`
 * mirror dono yahi bulate hain — isiliye alag function hai, inline
 * body nahi. Body `post("/v1/chat/completions")` se shabd-shah uthaya
 * gaya hai (sirf `return@post` -> `return`).
 */
private suspend fun handleChatCompletions(call: ApplicationCall, agent: HermesAgent?) {

    if (agent == null) {
        call.respond(
            HttpStatusCode.NotImplemented,
            ErrorResponse(
                ErrorBody(
                    message = "Chat abhi nahi bana — agent nahi juda.",
                    type = "not_implemented"
                )
            )
        )
        return
    }
    val body = try {
        lenientJson.parseToJsonElement(call.receiveText()).jsonObject
    } catch (e: Exception) {
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                ErrorBody(
                    message = "request body JSON nahi padha ja saka: ${e.message ?: ""}",
                    type = "invalid_request_error"
                )
            )
        )
        return
    }
    val stream = body["stream"]?.jsonPrimitive?.booleanOrNull ?: false
    val userText = body["messages"]?.jsonArray
        ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
        ?.lastOrNull { it["role"]?.jsonPrimitive?.content == "user" }
        ?.let { it["content"]?.jsonPrimitive?.content }
        ?.takeIf { it.isNotBlank() }
    if (userText == null) {
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                ErrorBody(
                    message = "messages me koi user message nahi mila.",
                    type = "invalid_request_error"
                )
            )
        )
        return
    }
    val sessionId = body["session_id"]?.jsonPrimitive?.content
        ?.takeIf { it.isNotBlank() }
        ?: call.request.header("X-Hermes-Session-Id")?.takeIf { it.isNotBlank() }
        ?: java.util.UUID.randomUUID().toString()
    val model = body["model"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }

    if (stream) {
        // §1 + §8 streaming — agent ka Flow SSE chunks me badal
        // kar bhejta hai (OpenAI-andaaz, `data: {...}` + [DONE]).
        // Asal roop: api_server.py ka `_sse_frame` wala rasta.
        call.respondTextWriter(ContentType.Text.EventStream) {
            val chunkId = "chatcmpl-$sessionId"
            val createdAt = System.currentTimeMillis() / 1000
            // SSE ke liye encodeDefaults=true — pehle chunk se
            // hi delta me role aaye (OpenAI jaisa); nulls nahi.
            val sseJson = Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
                explicitNulls = false
            }
            fun sseChunk(
                delta: ChatMessageDto,
                finishReason: String?,
                usage: ChatUsageResponse?
            ): String {
                val chunk = ChatCompletionsChunk(
                    id = chunkId,
                    created = createdAt,
                    model = model ?: "",
                    choices = listOf(
                        ChatChunkChoice(
                            delta = delta,
                            finishReason = finishReason
                        )
                    ),
                    usage = usage
                )
                return "data: " +
                    sseJson.encodeToString(
                        ChatCompletionsChunk.serializer(), chunk
                    ) + "\n\n"
            }
            /** SSE error event — turn fail ho toh client ko khabar. */
            fun sseError(message: String): String {
                val errorPayload = buildJsonObject {
                    putJsonObject("error") {
                        put("message", message)
                        put("type", "agent_error")
                    }
                }
                return "data: " +
                    sseJson.encodeToString(
                        JsonObject.serializer(), errorPayload
                    ) + "\n\n"
            }
            try {
                agent.runConversationStreaming(
                    TurnRequest(
                        sessionId = sessionId,
                        userText = userText,
                        requestModel = model
                    )
                ).collect { event ->
                    when (event) {
                        is TurnStreamEvent.TextDelta -> {
                            write(
                                sseChunk(
                                    ChatMessageDto(
                                        role = "assistant",
                                        content = event.text
                                    ),
                                    finishReason = null,
                                    usage = null
                                )
                            )
                            flush()
                        }
                        is TurnStreamEvent.ToolCalls -> {
                            write(
                                sseChunk(
                                    ChatMessageDto(
                                        role = "assistant",
                                        toolCalls = event.calls.map { toolCall ->
                                            ToolCallDto(
                                                id = toolCall.id,
                                                function = FunctionCallDto(
                                                    name = toolCall.name,
                                                    arguments = toolCall.arguments
                                                )
                                            )
                                        }
                                    ),
                                    finishReason = null,
                                    usage = null
                                )
                            )
                            flush()
                        }
                        is TurnStreamEvent.TurnFinished -> {
                            val finished = event.result
                            if (finished.status == TurnStatus.Failed) {
                                // Fail turn — aakhri chunk ki jagah
                                // error event (client ko khabar mile).
                                write(
                                    sseError(
                                        finished.error ?: "turn fail ho gaya"
                                    )
                                )
                                flush()
                            } else {
                                val usage =
                                    if (finished.inputTokens > 0 || finished.outputTokens > 0) {
                                        ChatUsageResponse(
                                            promptTokens = finished.inputTokens,
                                            completionTokens = finished.outputTokens,
                                            totalTokens = finished.inputTokens + finished.outputTokens
                                        )
                                    } else {
                                        null
                                    }
                                write(
                                    sseChunk(
                                        ChatMessageDto(role = "assistant"),
                                        finishReason = if (finished.truncated) "length" else "stop",
                                        usage = usage
                                    )
                                )
                                flush()
                            }
                        }
                    }
                }
                write("data: [DONE]\n\n")
                flush()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Beech me fail — client ko SSE error event,
                // phir [DONE] (status pehle hi 200 ho chuka hai,
                // isliye JSON error ab nahi bhej sakte).
                write(sseError(e.message ?: "turn fail ho gaya"))
                write("data: [DONE]\n\n")
                flush()
            }
        }
        return
    }

    val result = try {
        agent.runConversation(
            TurnRequest(
                sessionId = sessionId,
                userText = userText,
                requestModel = model
            )
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        call.respond(
            HttpStatusCode.BadGateway,
            ErrorResponse(
                ErrorBody(
                    message = "${e.javaClass.name}: ${e.message ?: "turn fail ho gaya"}",
                    type = "agent_error"
                )
            )
        )
        return
    }
    when (result.status) {
        TurnStatus.Failed -> {
            val message = result.error ?: "turn fail ho gaya"
            // Chunav ki kami (provider/model/base URL) = caller ki
            // galti (400); baaki (auth/network) = 502.
            val isClientError = message.startsWith("koi provider") ||
                message.startsWith("koi model") ||
                message.startsWith("anjaana provider") ||
                message.contains("base URL")
            call.respond(
                if (isClientError) HttpStatusCode.BadRequest else HttpStatusCode.BadGateway,
                ErrorResponse(
                    ErrorBody(
                        message = message,
                        type = if (isClientError) "invalid_request_error" else "agent_error"
                    )
                )
            )
        }
        else -> {
            val content = result.finalMessage?.content ?: ""
            call.respond(
                ChatCompletionsResponse(
                    id = "chatcmpl-$sessionId-${result.iterations}",
                    created = System.currentTimeMillis() / 1000,
                    model = model ?: "",
                    choices = listOf(
                        ChatChoiceResponse(
                            message = ChatMessageDto(role = "assistant", content = content),
                            finishReason = if (result.truncated) "length" else "stop"
                        )
                    ),
                    usage = ChatUsageResponse(
                        promptTokens = result.inputTokens,
                        completionTokens = result.outputTokens,
                        totalTokens = result.inputTokens + result.outputTokens
                    )
                )
            )
        }
    }
}

/**
 * §6a clarify — pending sawal padhna. Nanga route aur `/p/<profile>/`
 * mirror dono yahi bulate hain. Body `get("/v1/clarify/pending")` se
 * shabd-shah uthaya gaya hai (sirf `return@get` -> `return`).
 */
private suspend fun handleClarifyPending(call: ApplicationCall, clarifyStore: ClarifyStore?) {
    if (clarifyStore == null) {
        call.respond(
            HttpStatusCode.NotImplemented,
            ErrorResponse(
                ErrorBody(
                    message = "Clarify abhi nahi juda — store nahi mila.",
                    type = "not_implemented"
                )
            )
        )
        return
    }
    call.respond(
        ClarifyPendingResponse(
            data = clarifyStore.pendingQuestions.value.map { it.toInfo() }
        )
    )
}

/**
 * §6a clarify — pending sawal ka jawab. Body
 * `post("/v1/clarify/{id}/answer")` se shabd-shah (sirf `return@post`
 * -> `return`).
 */
private suspend fun handleClarifyAnswer(call: ApplicationCall, clarifyStore: ClarifyStore?) {
    if (clarifyStore == null) {
        call.respond(
            HttpStatusCode.NotImplemented,
            ErrorResponse(
                ErrorBody(
                    message = "Clarify abhi nahi juda — store nahi mila.",
                    type = "not_implemented"
                )
            )
        )
        return
    }
    val clarifyId = call.parameters["id"].orEmpty()
    if (!clarifyStore.hasPending(clarifyId)) {
        call.respond(
            HttpStatusCode.NotFound,
            ErrorResponse(
                ErrorBody(
                    message = "Pending clarify '$clarifyId' nahi mila (jawag mil chuka ya samay khatm).",
                    type = "not_found"
                )
            )
        )
        return
    }
    val body = try {
        lenientJson.parseToJsonElement(call.receiveText()).jsonObject
    } catch (e: Exception) {
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                ErrorBody(
                    message = "request body JSON nahi padha ja saka: ${e.message ?: ""}",
                    type = "invalid_request_error"
                )
            )
        )
        return
    }
    val answersObj = body["answers"] as? JsonObject
    if (answersObj == null) {
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                ErrorBody(
                    message = "body me `answers` object chahiye: {\"answers\": {\"q0\": \"...\"}}",
                    type = "invalid_request_error"
                )
            )
        )
        return
    }
    val answers: Map<String, kotlinx.serialization.json.JsonElement?> =
        answersObj.entries.associate { (qid, value) -> qid to value }
    val accepted = clarifyStore.answer(clarifyId, answers)
    call.respond(if (accepted) ClarifyAck(ok = true) else ClarifyAck(ok = false))
}

/**
 * §6a clarify — pending sawal ko radd karna. Body
 * `post("/v1/clarify/{id}/cancel")` se shabd-shah (sirf `return@post`
 * -> `return`).
 */
private suspend fun handleClarifyCancel(call: ApplicationCall, clarifyStore: ClarifyStore?) {
    if (clarifyStore == null) {
        call.respond(
            HttpStatusCode.NotImplemented,
            ErrorResponse(
                ErrorBody(
                    message = "Clarify abhi nahi juda — store nahi mila.",
                    type = "not_implemented"
                )
            )
        )
        return
    }
    val clarifyId = call.parameters["id"].orEmpty()
    val cancelled = clarifyStore.cancel(clarifyId)
    if (!cancelled) {
        call.respond(
            HttpStatusCode.NotFound,
            ErrorResponse(
                ErrorBody(
                    message = "Pending clarify '$clarifyId' nahi mila (jawag mil chuka ya samay khatm).",
                    type = "not_found"
                )
            )
        )
        return
    }
    call.respond(ClarifyAck(ok = true))
}

/**
 * §6a approval — pending anumati padhna. Body
 * `get("/v1/approvals/pending")` se shabd-shah (sirf `return@get` ->
 * `return`).
 */
private suspend fun handleApprovalPending(call: ApplicationCall, approvalGate: ApprovalGate?) {
    if (approvalGate == null) {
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
    call.respond(
        ApprovalsPendingResponse(
            data = approvalGate.pendingRequests.value.map { req ->
                PendingApprovalInfo(
                    id = req.id,
                    toolName = req.toolName,
                    summary = req.summary,
                    sessionId = req.sessionKey,
                    command = req.command,
                    description = req.description,
                    patternKey = req.patternKey,
                    smartDenied = req.smartDenied,
                    allowPersistChoices = req.allowPersistChoices,
                    createdAt = req.createdAtMs
                )
            }
        )
    )
}

/**
 * §6a approval — pending anumati ka jawab. Body
 * `post("/v1/approvals/{id}/answer")` se shabd-shah (sirf `return@post`
 * -> `return`).
 */
private suspend fun handleApprovalAnswer(call: ApplicationCall, approvalGate: ApprovalGate?) {
    if (approvalGate == null) {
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
    val approvalId = call.parameters["id"].orEmpty()
    val body = try {
        lenientJson.parseToJsonElement(call.receiveText()).jsonObject
    } catch (e: Exception) {
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                ErrorBody(
                    message = "request body JSON nahi padha ja saka: ${e.message ?: ""}",
                    type = "invalid_request_error"
                )
            )
        )
        return
    }
    val choice = body["choice"]?.let { element ->
        runCatching { element.jsonPrimitive.content }.getOrNull()
    }?.takeIf { it.isNotBlank() }
    if (choice == null) {
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                ErrorBody(
                    message = "body me `choice` chahiye: \"once\"|\"session\"|\"always\"|\"deny\".",
                    type = "invalid_request_error"
                )
            )
        )
        return
    }
    val reason = body["reason"]?.let { element ->
        runCatching { element.jsonPrimitive.content }.getOrNull()
    }
    val accepted = approvalGate.resolveChoice(approvalId, choice, reason)
    if (!accepted) {
        call.respond(
            HttpStatusCode.NotFound,
            ErrorResponse(
                ErrorBody(
                    message = "Pending approval '$approvalId' nahi mila (jawag mil chuka ya samay khatm).",
                    type = "not_found"
                )
            )
        )
        return
    }
    call.respond(ClarifyAck(ok = true))
}

/**
 * §6a approval — pending anumati wapas lena. Body
 * `post("/v1/approvals/{id}/cancel")` se shabd-shah (sirf `return@post`
 * -> `return`).
 */
private suspend fun handleApprovalCancel(call: ApplicationCall, approvalGate: ApprovalGate?) {
    if (approvalGate == null) {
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
    val approvalId = call.parameters["id"].orEmpty()
    val body = try {
        lenientJson.parseToJsonElement(call.receiveText()).jsonObject
    } catch (_: Exception) {
        null
    }
    val cause = body?.get("cause")?.let { element ->
        runCatching { element.jsonPrimitive.content }.getOrNull()
    }?.takeIf { it.isNotBlank() } ?: "withdrawn"
    val withdrawn = approvalGate.withdrawRequest(approvalId, cause)
    if (!withdrawn) {
        call.respond(
            HttpStatusCode.NotFound,
            ErrorResponse(
                ErrorBody(
                    message = "Pending approval '$approvalId' nahi mila (jawag mil chuka ya samay khatm).",
                    type = "not_found"
                )
            )
        )
        return
    }
    call.respond(ClarifyAck(ok = true))
}
