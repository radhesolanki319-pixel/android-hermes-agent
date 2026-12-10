package com.hermes.agent.tools.connectors

import kotlinx.serialization.json.JsonObject

/**
 * Connector gateway client — PARITY_LIST §6a `manage_connections`.
 *
 * Asal roop: `tools/connectors/gateway/client.py` ka `ConnectorClient`
 * (hosted gateway: Gmail/Notion jaisi accounts). Android par iska
 * implementation §9 ke gateway adapter ke saath aayega; tab tak
 * gateway `null` hai aur engine store + saaf galti se kaam chalata
 * hai. Koi key yaha nahi — client apni key khud sambhalta hai.
 */
data class MintEntry(
    val connector: String,
    /** Gateway ka status: "active" / "initiated" / "failed" / ... */
    val status: String,
    val statusReason: String = "",
    val connectUrl: String? = null,
    val connectionId: String? = null
)

interface ConnectorGateway {
    /**
     * Gateway ki poori account list — har item `{connector, connected,
     * ...}` (asal `list_connectors()`; engine filter + hint jodta hai).
     */
    suspend fun listConnectors(): List<JsonObject>

    /**
     * Diye gaye naam ke liye connect link banao — asal
     * `client.connections(names, reinitiate, **return_to_args)`.
     * `opId` wahi operation id hai jo vendor ke done page par
     * wapas aata hai.
     */
    suspend fun mintConnections(names: List<String>, reinitiate: Boolean, opId: String): List<MintEntry>

    /**
     * Ek account ki taaza haalat — asal `account_status(connection_id)`.
     * `null` = is tick me lagane ko kuch nahi (404 / rate-limit /
     * read fail — watcher chup-chaap agle tick par jata hai).
     */
    suspend fun accountStatus(connectionId: String, timeoutSeconds: Double): JsonObject?
}
