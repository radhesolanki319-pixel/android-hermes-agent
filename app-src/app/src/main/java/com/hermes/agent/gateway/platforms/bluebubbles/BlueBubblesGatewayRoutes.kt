package com.hermes.agent.gateway.platforms.bluebubbles

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Gateway routes seam — asal aiohttp routes (`_handle_webhook`,
// `/health`) ke native roop. Android par phone public HTTPS
// endpoint nahi kholta, isliye yeh entry points hain jinhe
// HermesApiServer se jodna hai (Telegram ke `handleWebhookUpdate`
// jaisa). Webhook secret nahi — password query param me aata hai
// (BlueBubbles server header nahi bhej sakta); auth adapter ke
// andar fail-closed hai.
//
// Pending wiring (HermesApp / HermesApiServer):
//  - `POST <webhookPath>` → `handleWebhook(body, query, headers)`
//  - `GET /health` → `health()` (asal aiohttp `/health` route)
//  - Adapter `connect()` ke baad `registerWebhook()` Mac server ko
//    yahi URL deta hai; `/p/<profile>/...` shared-listener prefix
//    (asal `serves_profile_prefix = True`) gateway layer me judta hai.

// ---- Health payload (asal aiohttp `/health` route: plain `ok`) ----

/** Health payload — adapter haal + webhook path (gateway status ke liye). */
fun BlueBubblesAdapter.healthJson(): JsonObject = buildJsonObject {
    put("platform", BLUEBUBBLES_PLATFORM_ID)
    put("state", state.name.lowercase())
    put("webhook_path", configWebhookPath())
    put("server_url", blueBubblesSafeUrlForLog(normalizeBlueBubblesServerUrl(configServerUrl())))
    put("private_api", privateApiEnabled)
    put("helper_connected", helperConnected)
    fatalError?.let { put("fatal_error", it) }
}

/** Adapter ka webhook path — routes bandhne ke liye. */
fun BlueBubblesAdapter.configWebhookPath(): String = webhookPath()

/** Adapter ka server URL — health payload ke liye (password nahi). */
fun BlueBubblesAdapter.configServerUrl(): String = serverUrl()

/**
 * Gateway routes — asal aiohttp routes ke native roop.
 *
 * @param adapter live adapter (HermesApp deta hai).
 */
class BlueBubblesGatewayRoutes(private val adapter: BlueBubblesAdapter) {

    /** Route table — (method, path) → handler ka naam. */
    fun routes(): List<Pair<String, String>> {
        val base = adapter.configWebhookPath()
        return listOf(
            "POST" to base,
            "GET" to "$base/health",
            "GET" to "/health"
        )
    }

    /**
     * Inbound webhook — asal `_handle_webhook`. Mac server POST
     * karta hai; password query (`?password=...`) ya header
     * (`x-password` / `x-guid` / `x-bluebubbles-guid`) me hota hai.
     * Returns (HTTP status, body).
     */
    suspend fun handleWebhook(
        rawBody: ByteArray,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, String> = adapter.handleWebhook(rawBody, query, headers)

    /** Health payload — asal `/health` route (plain `ok` + adapter haal). */
    fun health(): JsonObject = adapter.healthJson()
}
