package com.hermes.agent.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * GET /v1/capabilities — PARITY_LIST §8: "client ko server ki
 * suvidhaon ki list".
 *
 * Asal roop: `gateway/platforms/api_server.py` ka `_handle_capabilities`
 * (stable, machine-readable API surface — bahari UIs ke liye). Yaha
 * payload wahi aakaar rakhta hai (object / platform / model / auth /
 * runtime / features / endpoints), par har flag Android server ke
 * SACH ke hisaab se hai — jo route/feature abhi nahi bana, woh
 * `false` hai (ya endpoints table me hai hi nahi). Jaise-jaise §8
 * ke baaki hisse (responses / runs / sessions / skills / toolsets /
 * model options / approval SSE / hosted rooms / webhooks / hooks)
 * bante jayenge, unke flags yahi flip honge — koi flag pehle se true
 * nahi likha jata.
 *
 * Asal se farak (saaf likhe):
 * - `runs_idempotency`: asal ek object hai {supported, durable,
 *   retention_seconds}; Android par runs hai hi nahi, isliye
 *   {supported:false, durable:false, retention_seconds:0}.
 * - `_STATIC_FEATURE_FLAGS` ka `session_key_header`
 *   ("X-Hermes-Session-Key") yaha NAHI hai — Android server session
 *   key auth padhta hi nahi (sirf `X-Hermes-Session-Id` continuity
 *   header, jo chat completions me asal me padha jata hai).
 * - `browser_extension_control`: enabled=false (browser tools
 *   WebView se hain, extension-control protocol nahi); isliye
 *   `artifact_transport` / `transports` wale nested blocks bhi nahi
 *   hain — woh enabled feature ke raaste hote hain, jo yaha maujood
 *   hi nahi.
 * - `endpoints`: sirf wohi routes jo server asal me serve karta hai
 *   (asal table ke responses/runs/sessions/skills/toolsets/
 *   model_options/browser_control/artifact raaste unke hisse banne
 *   par judenge).
 * - `model`: Settings me chuna hua model (na chuna ho toh khaali —
 *   koi default nahi).
 * - `auth.required`: hamesha true — interceptor har /v1/ route par
 *   Bearer key maangta hai (key Keystore se banti hai).
 * - `cors`: false — Ktor module me CORS install nahi hai.
 */
@Serializable
data class CapabilitiesResponse(
    val `object`: String = "hermes.api_server.capabilities",
    val platform: String = "hermes-agent",
    val model: String,
    val auth: CapabilitiesAuth,
    val runtime: CapabilitiesRuntime,
    val features: CapabilitiesFeatures,
    val endpoints: Map<String, CapabilityEndpoint>
)

@Serializable
data class CapabilitiesAuth(
    val type: String = "bearer",
    val required: Boolean
)

@Serializable
data class CapabilitiesRuntime(
    val mode: String = "server_agent",
    @SerialName("tool_execution") val toolExecution: String = "server",
    @SerialName("split_runtime") val splitRuntime: Boolean = false,
    val description: String = "The API server creates a server-side Hermes AIAgent; " +
        "tools execute on the API-server host unless a future " +
        "explicit split-runtime mode is enabled."
)

@Serializable
data class RunsIdempotencyCapabilities(
    val supported: Boolean = false,
    val durable: Boolean = false,
    @SerialName("retention_seconds") val retentionSeconds: Int = 0
)

@Serializable
data class BrowserExtensionControl(
    val enabled: Boolean = false,
    @SerialName("protocol_version") val protocolVersion: Int = 1,
    val capabilities: List<String> = emptyList(),
    @SerialName("artifact_capabilities") val artifactCapabilities: List<String> = emptyList(),
    @SerialName("developer_capabilities") val developerCapabilities: List<String> = emptyList(),
    @SerialName("developer_mode") val developerMode: Boolean = false,
    @SerialName("real_browser_actions") val realBrowserActions: Boolean = false
)

@Serializable
data class CapabilitiesFeatures(
    @SerialName("chat_completions") val chatCompletions: Boolean = true,
    @SerialName("chat_completions_streaming") val chatCompletionsStreaming: Boolean = true,
    @SerialName("responses_api") val responsesApi: Boolean = true,
    @SerialName("responses_streaming") val responsesStreaming: Boolean = true,
    @SerialName("run_submission") val runSubmission: Boolean = false,
    @SerialName("runs_idempotency") val runsIdempotency: RunsIdempotencyCapabilities =
        RunsIdempotencyCapabilities(),
    // Asal _STATIC_FEATURE_FLAGS — wahi order, Android ke sach ke saath.
    @SerialName("run_status") val runStatus: Boolean = false,
    @SerialName("run_events_sse") val runEventsSse: Boolean = false,
    @SerialName("run_stop") val runStop: Boolean = false,
    @SerialName("run_steer") val runSteer: Boolean = false,
    @SerialName("run_approval_response") val runApprovalResponse: Boolean = false,
    @SerialName("tool_progress_events") val toolProgressEvents: Boolean = false,
    @SerialName("approval_events") val approvalEvents: Boolean = false,
    @SerialName("session_resources") val sessionResources: Boolean = false,
    @SerialName("model_options") val modelOptions: Boolean = false,
    @SerialName("session_chat") val sessionChat: Boolean = false,
    @SerialName("session_chat_streaming") val sessionChatStreaming: Boolean = false,
    @SerialName("session_fork") val sessionFork: Boolean = false,
    @SerialName("session_model_lock") val sessionModelLock: Boolean = false,
    @SerialName("reasoning_streaming") val reasoningStreaming: Boolean = false,
    @SerialName("admin_config_rw") val adminConfigRw: Boolean = false,
    @SerialName("jobs_admin") val jobsAdmin: Boolean = false,
    @SerialName("memory_write_api") val memoryWriteApi: Boolean = false,
    @SerialName("skills_api") val skillsApi: Boolean = false,
    @SerialName("audio_api") val audioApi: Boolean = false,
    @SerialName("realtime_voice") val realtimeVoice: Boolean = false,
    @SerialName("session_continuity_header") val sessionContinuityHeader: String =
        "X-Hermes-Session-Id",
    val cors: Boolean = false,
    @SerialName("browser_extension_control") val browserExtensionControl: BrowserExtensionControl =
        BrowserExtensionControl()
)

@Serializable
data class CapabilityEndpoint(
    val method: String,
    val path: String
)

/**
 * Is server ke asal routes — sirf wahi jo `hermesModule` me bane
 * hain. Naya §8 route bante hi yaha bhi judna chahiye (aur uska
 * feature flag bhi flip hona chahiye).
 */
fun androidCapabilityEndpoints(): Map<String, CapabilityEndpoint> = linkedMapOf(
    "health" to CapabilityEndpoint("GET", "/health"),
    "models" to CapabilityEndpoint("GET", "/v1/models"),
    "providers" to CapabilityEndpoint("GET", "/v1/providers"),
    "capabilities" to CapabilityEndpoint("GET", "/v1/capabilities"),
    "chat_completions" to CapabilityEndpoint("POST", "/v1/chat/completions"),
    "responses_create" to CapabilityEndpoint("POST", "/v1/responses"),
    "responses_get" to CapabilityEndpoint("GET", "/v1/responses/{id}"),
    "responses_delete" to CapabilityEndpoint("DELETE", "/v1/responses/{id}"),
    "clarify_pending" to CapabilityEndpoint("GET", "/v1/clarify/pending"),
    "clarify_answer" to CapabilityEndpoint("POST", "/v1/clarify/{id}/answer"),
    "clarify_cancel" to CapabilityEndpoint("POST", "/v1/clarify/{id}/cancel"),
    "runs_create" to CapabilityEndpoint("POST", "/v1/runs"),
    "runs_get" to CapabilityEndpoint("GET", "/v1/runs/{id}"),
    "runs_stop" to CapabilityEndpoint("POST", "/v1/runs/{id}/stop"),
    "runs_steer" to CapabilityEndpoint("POST", "/v1/runs/{id}/steer"),
    "runs_approval" to CapabilityEndpoint("POST", "/v1/runs/{id}/approval"),
    "api_sessions" to CapabilityEndpoint("GET", "/api/sessions"),
    "api_sessions_create" to CapabilityEndpoint("POST", "/api/sessions"),
    "skills_list" to CapabilityEndpoint("GET", "/v1/skills"),
    "approvals_sse" to CapabilityEndpoint("GET", "/v1/approvals/sse"),
    "rooms_list" to CapabilityEndpoint("GET", "/v1/rooms"),
    "rooms_create" to CapabilityEndpoint("POST", "/v1/rooms"),
    "approvals_pending" to CapabilityEndpoint("GET", "/v1/approvals/pending"),
    "approval_answer" to CapabilityEndpoint("POST", "/v1/approvals/{id}/answer"),
    "approval_cancel" to CapabilityEndpoint("POST", "/v1/approvals/{id}/cancel")
)

/** Poora capabilities payload — route sirf yahi bulata hai. */
fun buildCapabilitiesPayload(
    model: String,
    authRequired: Boolean = true,
    cors: Boolean = false
): CapabilitiesResponse = CapabilitiesResponse(
    model = model,
    auth = CapabilitiesAuth(required = authRequired),
    runtime = CapabilitiesRuntime(),
    features = CapabilitiesFeatures(cors = cors),
    endpoints = androidCapabilityEndpoints()
)
