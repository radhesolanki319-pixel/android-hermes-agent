package com.hermes.agent.gateway

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderRegistry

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
 * Key ki jaanch (FINAL_PLAN §3b): har `/v1/*` request par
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
    private val openAiClient: OpenAiClient? = null
) {
    private var engine: ApplicationEngine? = null

    val isRunning: Boolean
        get() = engine != null

    fun start() {
        if (engine != null) return
        // Key pehle se bani ho — warna pehla /v1/* call bina wajah 401 payega.
        keyVerifier.ensureKeyExists()
        engine = embeddedServer(CIO, port = port, host = host) {
            hermesModule(keyVerifier, providerKeyStore, providerConfigStore, openAiClient)
        }.start(wait = false)
    }

    fun stop() {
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

@Serializable
data class ErrorBody(val message: String, val type: String)

@Serializable
data class ErrorResponse(val error: ErrorBody)

// ---------------------------------------------------------------------------
// Routes — list asal api_server.py ke _CAPABILITY_ENDPOINTS se pakki hai
// (notes/gateway §2). Kadam 1 me sirf /health asal hai.
// ---------------------------------------------------------------------------

fun Application.hermesModule(
    keyVerifier: ServerKeyVerifier,
    providerKeyStore: ProviderKeyStore? = null,
    providerConfigStore: ProviderConfigStore? = null,
    openAiClient: OpenAiClient? = null
) {
    install(ContentNegotiation) { json() }

    // Key ki jaanch — routing se pehle, sirf /v1/* raasto par.
    // Asal api_server.py ki tarah: header me `Authorization: Bearer <key>`.
    intercept(ApplicationCallPipeline.Call) {
        if (call.request.path().startsWith("/v1/")) {
            val provided = call.request.header(HttpHeaders.Authorization)
                ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                ?.substring(7)
            if (!keyVerifier.verify(provided)) {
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
         * TODO Kadam 3: agent loop se asal chat round-trip hoga
         * (turn context → model call → tool round → finalize).
         * Key ki jaanch is route par pehle se lagi hai (upar intercept).
         * Abhi saaf 501 — jhootha jawab dene se behtar hai.
         */
        post("/v1/chat/completions") {
            call.respond(
                HttpStatusCode.NotImplemented,
                ErrorResponse(
                    ErrorBody(
                        message = "Chat abhi nahi bana — FINAL_PLAN Kadam 3 me aayega.",
                        type = "not_implemented"
                    )
                )
            )
        }
    }
}

/**
 * /v1/models ke liye model ids — Kadam 2 ki fetch_models fallback-soch.
 * Provider chuna ho toh live list (na mile toh uski fallback); koi
 * provider chuna na ho toh saare profiles ki fallback lists, dedup karke.
 */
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
