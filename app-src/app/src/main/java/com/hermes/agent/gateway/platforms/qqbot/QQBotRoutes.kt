package com.hermes.agent.gateway.platforms.qqbot

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Gateway registration seam — asal `gateway/platforms/qqbot/`
// package ka HermesApiServer se judne wala hissa (WhatsApp Cloud
// `GatewayWhatsAppCloudRoutes` precedent jaisa).
//
// ZAROORI SACH — QQ Bot API v2 me inbound webhook NAHI hai:
// inbound sirf WebSocket gateway se aata hai (adapter `connect()`
// khud kholta hai). Isliye yahan koi webhook verify / signature
// route nahi hai. `handleGatewayPayload` sirf ek local dispatch
// seam hai — gateway server / relay / test se ek QQ gateway payload
// (Hello / Dispatch / ...) adapter ko dene ke liye. HermesApp
// wiring pending hai (adapter HermesApp.kt me register nahi hai).

/** Gateway me is adapter ka id — asal `Platform.QQBOT`. */
const val GATEWAY_QQBOT_PLATFORM_ID = QQBOT_PLATFORM_ID

/** Config section — asal `platforms.qq`. */
const val GATEWAY_QQBOT_CONFIG_SECTION = QQBOT_CONFIG_SECTION

/**
 * Gateway routes — QQ ka koi public inbound endpoint nahi hai,
 * isliye route table khaali hai. Adapter WebSocket khud kholta hai;
 * `handleGatewayPayload` relay/test seam hai.
 */
class GatewayQQBotRoutes(private val adapter: QQBotAdapter) {

    /** Route table — (method, path) → handler ka naam. QQ ke liye khaali (WS transport). */
    fun routes(): List<Pair<String, String>> = emptyList()

    /**
     * Gateway payload dispatch karo — asal `_dispatch_payload` ka
     * bahari seam (relay ya test se aaya QQ gateway JSON).
     * Returns false jab payload JSON hi na ho.
     */
    suspend fun handleGatewayPayload(rawJson: String): Boolean {
        return runCatching { adapter.handleGatewayPayload(rawJson) }.isSuccess
    }

    /** Health payload — adapter haal + fatal error. */
    fun health(): JsonObject = kotlinx.serialization.json.buildJsonObject {
        put("platform", QQBOT_PLATFORM_ID)
        put("state", adapter.state.name.lowercase())
        put("connected", adapter.isConnected)
        adapter.fatalError?.let { put("fatal_error", it) }
    }
}

/** Adapter ka platform id — routes bandhne ke liye. */
fun QQBotAdapter.gatewayPlatformId(): String = QQBOT_PLATFORM_ID

/** Adapter ka config section — routes bandhne ke liye. */
fun QQBotAdapter.gatewayConfigSection(): String = QQBOT_CONFIG_SECTION
