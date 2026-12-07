package com.hermes.agent.gateway

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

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
 * TODO (Kadam 1 ka baaki hissa): API_SERVER_KEY ki jaanch — key Android
 * Keystore se aayegi (FINAL_PLAN §3b), config file se nahi. Galat key par
 * server saaf mana karega. Tab tak server sirf 127.0.0.1 par bandha hai,
 * taaki bina key ke bhi woh phone ke bahar se na khule.
 */
class HermesApiServer(
    val port: Int = DEFAULT_PORT,
    private val host: String = "127.0.0.1"
) {
    private var engine: ApplicationEngine? = null

    val isRunning: Boolean
        get() = engine != null

    fun start() {
        if (engine != null) return
        engine = embeddedServer(CIO, port = port, host = host) {
            hermesModule()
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

fun Application.hermesModule() {
    install(ContentNegotiation) { json() }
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
         * TODO Kadam 2: provider registry se asal model list aayegi
         * (fetch_models ki fallback-soch ke saath — notes/providers §5).
         * Abhi khaali list, taaki client jud toh jaye.
         */
        get("/v1/models") {
            call.respond(ModelsResponse(data = emptyList()))
        }

        /**
         * TODO Kadam 3: agent loop se asal chat round-trip hoga
         * (turn context → model call → tool round → finalize).
         * TODO Kadam 1 (baaki): Keystore wali key jaanch isse pehle lagegi.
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
