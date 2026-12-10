package com.hermes.agent.plugins.meet

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.util.UUID

/**
 * Remote node parat (asal v3) — `plugins/google_meet/node/` ka port.
 *
 * Asal vyavastha: bot kisi doosri machine (node) par chal sakta
 * hai jaha signed-in Chrome hai — gateway WebSocket par token-wale
 * JSON envelopes bhejta hai, node bot chalata hai. Android ke liye
 * yahi asal raasta hai (phone par bot jud nahi sakta, par node ko
 * hukm de sakta hai).
 *
 * Is file me teen hisse hain:
 * - [MeetNodeProtocol] — envelope banana / jaanchna (asal
 *   `node/protocol.py`, akshar-ba-akshar).
 * - [MeetNodeRegistry] — approved nodes ki file (asal
 *   `node/registry.py`, `meetings/nodes.json`).
 * - [MeetNodeClient] — transport ka seam. Asal client har RPC par
 *   ek WebSocket kholta hai, request bhejta hai, id milakar jawab
 *   padhta hai (galti envelope par RuntimeError). Android par
 *   OkHttp WebSocket wala asal client wiring ke samay is seam ke
 *   peeche lagega — tab tak koi nakli client NAHI banaya gaya hai.
 */

/** Wire protocol — asal `node/protocol.py`. */
object MeetNodeProtocol {

    /** Kabul request kismein — asal `VALID_REQUEST_TYPES`. */
    val VALID_REQUEST_TYPES: Set<String> = setOf("start_bot", "stop", "status", "transcript", "say", "ping")

    /**
     * Asal `make_request` — `{type, id, token, payload}` envelope.
     * reqId na mile toh uuid4 hex (asal).
     */
    fun makeRequest(type: String, token: String, payload: JsonObject, reqId: String? = null): JsonObject {
        require(type.isNotEmpty()) { "type must be a non-empty string" }
        require(type in VALID_REQUEST_TYPES) { "unknown request type: ${pyRepr(type)}" }
        return buildJsonObject {
            put("type", JsonPrimitive(type))
            put("id", JsonPrimitive(reqId ?: UUID.randomUUID().toString().replace("-", "")))
            put("token", JsonPrimitive(token))
            put("payload", payload)
        }
    }

    /** Asal `make_response` — jawab id se milaya jata hai, type se nahi. */
    fun makeResponse(reqId: String, payload: JsonObject): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("response"))
        put("id", JsonPrimitive(reqId))
        put("payload", payload)
    }

    /** Asal `make_error`. */
    fun makeError(reqId: String, error: String): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("error"))
        put("id", JsonPrimitive(reqId))
        put("error", JsonPrimitive(error))
    }

    /** Asal `encode` — ghana JSON, bina ASCII-escape ke. */
    fun encode(msg: JsonObject): String = Json.encodeToString(JsonElement.serializer(), msg)

    /**
     * Asal `decode` — envelope bharosa-mand aakar me hai ya nahi;
     * na ho toh IllegalArgumentException (asal ValueError).
     */
    fun decode(raw: String): JsonObject {
        val element = try {
            meetJson.parseToJsonElement(raw)
        } catch (e: Exception) {
            throw IllegalArgumentException("malformed JSON: ${e.message}")
        }
        val obj = element as? JsonObject
            ?: throw IllegalArgumentException("envelope must be a JSON object")
        for (key in listOf("type", "id")) {
            val value = obj[key] as? JsonPrimitive
            if (value == null || !value.isString) {
                throw IllegalArgumentException("envelope missing string '$key'")
            }
        }
        return obj
    }

    /**
     * Asal `validate_request` — (sach, kaaran) ki jodi; kaaran
     * client ko bhejna surakshit hai. Jaanch ka kram asal jaisa:
     * pehli asafal jaanch hi kaaran banti hai.
     */
    fun validateRequest(msg: JsonObject, expectedToken: String): Pair<Boolean, String> {
        val type = (msg["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (type.isNullOrEmpty()) return false to "missing or non-string 'type'"
        if (type !in VALID_REQUEST_TYPES) return false to "unknown request type: ${pyRepr(type)}"
        val id = (msg["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (id.isNullOrEmpty()) return false to "missing or non-string 'id'"
        val token = (msg["token"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (token.isNullOrEmpty()) return false to "missing token"
        if (token != expectedToken) return false to "token mismatch"
        if (msg["payload"] !is JsonObject) return false to "payload must be a dict"
        return true to ""
    }
}

/**
 * Approved nodes ki file-parat — asal `node/registry.py`.
 *
 * File ka roop asal jaisa: ek object jiske `nodes` ke andar
 * naam se entry (url, token, added_at). Token yaha sirf file me
 * rehta hai — code me koi token NAHI likha hai; node approve
 * karna user ka kaam hai (asal `hermes meet node approve`).
 */
class MeetNodeRegistry(
    private val registryFile: File,
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private fun loadNodes(): Map<String, JsonObject> {
        val root = readJsonObjectFile(registryFile) ?: return emptyMap()
        val nodes = root["nodes"] as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, JsonObject>()
        for ((name, value) in nodes) {
            (value as? JsonObject)?.let { out[name] = it }
        }
        return out
    }

    private fun saveNodes(nodes: Map<String, JsonObject>) {
        val root = buildJsonObject {
            put("nodes", buildJsonObject {
                for ((name, entry) in nodes) put(name, entry)
            })
        }
        atomicWriteJsonFile(registryFile, root)
    }

    private fun withName(name: String, entry: JsonObject): JsonObject = buildJsonObject {
        put("name", JsonPrimitive(name))
        for ((key, value) in entry) put(key, value)
    }

    /** Asal `get` — naam wali entry (naam jodkar), ya null. */
    fun get(name: String): JsonObject? {
        val entry = loadNodes()[name] ?: return null
        return withName(name, entry)
    }

    /**
     * Asal `add` — teeno manein khaali na ho; khaali ho toh
     * IllegalArgumentException (asal ValueError, wahi sandesh).
     */
    fun add(name: String, url: String, token: String) {
        require(name.isNotEmpty()) { "node name must be a non-empty string" }
        require(url.isNotEmpty()) { "url must be a non-empty string" }
        require(token.isNotEmpty()) { "token must be a non-empty string" }
        val nodes = LinkedHashMap(loadNodes())
        nodes[name] = buildJsonObject {
            put("url", JsonPrimitive(url))
            put("token", JsonPrimitive(token))
            put("added_at", JsonPrimitive(clockMillis() / 1000.0))
        }
        saveNodes(nodes)
    }

    /** Asal `remove` — hata toh true. */
    fun remove(name: String): Boolean {
        val nodes = LinkedHashMap(loadNodes())
        if (nodes.remove(name) == null) return false
        saveNodes(nodes)
        return true
    }

    /** Asal `list_all` — naam ke kram me, har entry naam ke saath. */
    fun listAll(): List<JsonObject> =
        loadNodes().entries.sortedBy { it.key }.map { withName(it.key, it.value) }

    /**
     * Asal `resolve` — naam diya ho toh wahi node; na diya ho toh
     * ekmatra registered node (zero ya kai hon toh null — do-
     * arth wala faisla nahi hota).
     */
    fun resolve(name: String?): JsonObject? {
        if (!name.isNullOrEmpty()) return get(name)
        val all = listAll()
        return if (all.size == 1) all[0] else null
    }
}

/**
 * Node transport ka seam — asal `node/client.py` ke `NodeClient`
 * ke wahi chhah kaam. Har kaam jawab ka payload dict (JsonObject)
 * deta hai; galti envelope / id-mismatch par exception (asal
 * RuntimeError jaisa vyavhaar, tools parat use pakadti hai).
 *
 * Asal client ke payload roop:
 * start_bot — url, guest_name, headed, mode (+ duration ho toh);
 * transcript — last ho toh sirf wahi; say — text; baaki khaali.
 */
interface MeetNodeClient {
    fun startBot(
        url: String,
        guestName: String = "Hermes Agent",
        duration: String? = null,
        headed: Boolean = false,
        mode: String = "transcribe"
    ): JsonObject

    fun stop(): JsonObject

    fun status(): JsonObject

    fun transcript(last: Int? = null): JsonObject

    fun say(text: String): JsonObject

    fun ping(): JsonObject
}
