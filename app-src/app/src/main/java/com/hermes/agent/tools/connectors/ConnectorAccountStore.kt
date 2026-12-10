package com.hermes.agent.tools.connectors

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * Jude hue connector accounts ka store — PARITY_LIST §6a
 * `manage_connections` (status action ka Android roop).
 *
 * Asal me account list gateway client (`list_connectors`) se aati hai.
 * Android par abhi koi hosted gateway nahi hai (§9 adapter baad me) —
 * isliye `status` is store se jawab deta hai: user ne Settings se jo
 * account joda, woh yaha darj hota hai. Gateway judte hi uski list
 * is store se upar mani jayegi ([ManageConnectionsEngine]).
 *
 * Koi key/secret yaha nahi rehta — sirf slug + haalat. Secrets
 * `ProviderKeyStore` (Keystore) me rehte hain, hamesha ki tarah.
 */
data class ConnectorAccount(
    /** Connector slug — jaise "gmail" (hamesha lowercase). */
    val connector: String,
    /** Dikhane wala naam — na ho toh slug se banta hai. */
    val display: String = "",
    /** Abhi juda hua hai ya nahi. */
    val connected: Boolean = false,
    /** Gateway ne diya connection id (mint ke baad). */
    val connectionId: String? = null,
    /** Kab juda (epoch ms) — na ho toh null. */
    val connectedAtMs: Long? = null
) {
    /** `status` wale jawab me row ka aakaar (gateway item jaisa). */
    fun toJson(): JsonObject = buildJsonObject {
        put("connector", connector)
        put("connected", connected)
        if (display.isNotBlank()) put("display", display)
        if (connectionId != null) put("connection_id", connectionId)
        if (connectedAtMs != null) put("connected_at", connectedAtMs)
    }

    companion object {
        fun fromJson(obj: JsonObject): ConnectorAccount? {
            val connector = obj["connector"]?.jsonPrimitive?.contentOrNull
                ?.trim()?.lowercase().orEmpty()
            if (connector.isEmpty()) return null
            return ConnectorAccount(
                connector = connector,
                display = obj["display"]?.jsonPrimitive?.contentOrNull ?: "",
                connected = obj["connected"]?.jsonPrimitive?.contentOrNull
                    ?.toBooleanStrictOrNull() ?: false,
                connectionId = obj["connection_id"]?.jsonPrimitive?.contentOrNull,
                connectedAtMs = obj["connected_at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            )
        }
    }
}

interface ConnectorAccountStore {
    fun list(): List<ConnectorAccount>
    fun get(slug: String): ConnectorAccount?
    fun upsert(account: ConnectorAccount)
    /** Disconnect — tool se nahi hota (user-only); Settings UI ke liye. */
    fun remove(slug: String)
}

/** Test / memory wala store. */
class InMemoryConnectorAccountStore : ConnectorAccountStore {
    private val accounts = LinkedHashMap<String, ConnectorAccount>()

    override fun list(): List<ConnectorAccount> = accounts.values.toList()

    override fun get(slug: String): ConnectorAccount? =
        accounts[slug.trim().lowercase()]

    override fun upsert(account: ConnectorAccount) {
        accounts[account.connector.trim().lowercase()] = account
    }

    override fun remove(slug: String) {
        accounts.remove(slug.trim().lowercase())
    }
}

/**
 * File-backed store — `connectors/accounts.json` (app files dir).
 * Room schema chhede bina, `ResponseStore` ke file-backed roop jaisa.
 * Khaali/corrupt file = khaali store (fail-open, dobara likha jayega).
 */
class FileConnectorAccountStore(private val file: File) : ConnectorAccountStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var cache: LinkedHashMap<String, ConnectorAccount>? = null

    private fun load(): LinkedHashMap<String, ConnectorAccount> {
        synchronized(lock) {
            cache?.let { return it }
            val loaded = LinkedHashMap<String, ConnectorAccount>()
            try {
                if (file.exists()) {
                    val parsed = json.parseToJsonElement(file.readText())
                    val array = parsed as? JsonArray ?: JsonArray(emptyList())
                    for (element in array) {
                        val account = (element as? JsonObject)?.let { ConnectorAccount.fromJson(it) }
                        if (account != null) loaded[account.connector] = account
                    }
                }
            } catch (e: Exception) {
                // Corrupt file — khaali store; agla upsert dobara likhega.
            }
            cache = loaded
            return loaded
        }
    }

    private fun save(accounts: Map<String, ConnectorAccount>) {
        synchronized(lock) {
            try {
                file.parentFile?.mkdirs()
                val array = JsonArray(accounts.values.map { it.toJson() })
                file.writeText(
                    Json.encodeToString(JsonArray.serializer(), array)
                )
            } catch (e: Exception) {
                // Disk likhna fail — memory cache phir bhi sahi hai.
            }
        }
    }

    override fun list(): List<ConnectorAccount> = load().values.toList()

    override fun get(slug: String): ConnectorAccount? =
        load()[slug.trim().lowercase()]

    override fun upsert(account: ConnectorAccount) {
        val accounts = load()
        accounts[account.connector.trim().lowercase()] = account
        save(accounts)
    }

    override fun remove(slug: String) {
        val accounts = load()
        accounts.remove(slug.trim().lowercase())
        save(accounts)
    }
}
