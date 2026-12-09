package com.hermes.agent.plugins.platforms.raft

import android.util.Log
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.extraInt
import com.hermes.agent.plugins.platforms.extraString
import java.security.SecureRandom
import java.util.ArrayDeque

// Raft adapter — asal `plugins/platforms/raft/adapter.py` (577 lines)
// ka native roop. Raft ek external-agent channel hai: Raft (raft.build)
// ka CLI `raft agent bridge` khud Raft se baat karta hai; Hermes sirf
// ek **local wake endpoint** chalata hai jahan bridge content-free
// wake hint bhejta hai. Adapter message body ko kabhi chhoota nahi —
// agent Raft se baat Raft CLI se karta hai.
//
// Android form: **local HTTP endpoint** — gateway routes par
// `POST /wake` (Telegram precedent: HermesApp route se judta hai;
// phone par koi alag sunne wala socket nahi — gateway Ktor server hi
// route serve karta hai). Bridge spawn Android par nahi hota (CLI
// process spawn nahi hota, `raft` binary phone par nahi hai) — isliye
// bridge ko host par chalana padta hai aur wake endpoint gateway ke
// public route se judna padta hai. Yaha sirf wake/activity ka pure
// logic + endpoint handler hai; Ktor route wiring HermesApp pending.
//
// Wake flow (asal `_handle_wake`):
//  - Auth: header `x-raft-bridge-token` ka raw value — token na ho toh
//    connect() par auto-generate (secrets.token_hex jaisa).
//  - Body cap 16,384 bytes; JSON na ho toh 400.
//  - **Content-free gate**: payload me `content`/`message`/`text`
//    jaisa koi content field ho toh 400 `content_not_allowed` —
//    bridge sirf wake hint bhej sakta hai, message body nahi.
//  - Wake milte hi gateway session pipeline me ek internal event
//    inject hota hai (`_WAKE_PROMPT` text, chat `default` session,
//    user `raft-bridge`) — agent tab Raft CLI se khud padhta hai.
//  - Handler na juda ho toh 503 `not_ready`; kamyab wake 202.
//  - `/activity` (POST) — bridge activity events queue karta hai;
//    `/activity/drain?max=200` (GET) — queue khaali karke deta hai.
//  - `/health` — `{status: ok, platform: raft, runtimeSession, activity}`.
//
// Activity hooks (asal `_on_session_start` / `pre_llm_call` / ...):
// session lifecycle events activity queue me daale jaate hain taaki
// Raft side ko dikh sakein — yaha `reportActivity` public hai,
// HermesAgent hook wiring pending hai.
//
// NOT DONE (imaandaari se):
//  - `raft agent bridge` subprocess spawn — Android par CLI spawn
//    nahi hota; bridge host par chalana padta hai.
//  - Raft CLI se message padhna/bhejna — agent ke liye CLI tool ke
//    roop me pending (adapter ka kaam nahi, asal me bhi CLI karta hai).
//  - Ktor route wiring (`/wake`, `/activity`, `/activity/drain`,
//    `/health`) — HermesApp pending; yaha handler pure functions hain.

/** Asal constants. */
const val RAFT_DEFAULT_HOST = "127.0.0.1"
const val RAFT_DEFAULT_PORT = 0
const val RAFT_DEFAULT_PATH = "/wake"
const val RAFT_DEFAULT_RUNTIME_SESSION = "default"
const val RAFT_DEFAULT_MAX_BODY_BYTES = 16_384
const val RAFT_DEFAULT_ACTIVITY_QUEUE_CAP = 500
const val RAFT_WAKE_PROMPT = "Raft wake hint received. New Raft messages may be pending. If you have not read the Raft manual in this session, run `raft manual get raft-cli-overview` before using Raft commands."
const val RAFT_BRIDGE_TOKEN_HEADER = "x-raft-bridge-token"
const val RAFT_ACTIVITY_SCHEMA = "raft-activity.v1"
const val RAFT_ACTIVITY_DRAIN_SCHEMA = "raft-activity-drain.v1"
const val RAFT_ACTIVITY_CONTENT_CAP = 4096
const val RAFT_MAX_SCALAR_LENGTH = 120
val RAFT_WAKE_ID_KEYS = listOf("eventId", "attemptId", "messageId", "delivery_id", "wake_id", "id")
val RAFT_CONTENT_FIELDS = setOf("body", "content", "message", "messages", "preview", "snippet", "text")
val RAFT_ACTIVITY_ALLOWED_FIELDS = setOf(
    "schema", "eventId", "sessionId", "hookEventName", "status", "occurredAt",
    "toolName", "toolInput", "toolOutput", "toolInputTruncated", "toolOutputTruncated",
    "truncated", "errorClass", "durationMs"
)

/** Asal `RaftAdapter` config — `host`, `port`, `path`, `bridge_token`, `runtime_session`, `max_body_bytes`. */
data class RaftAdapterConfig(
    val host: String = RAFT_DEFAULT_HOST,
    val port: Int = RAFT_DEFAULT_PORT,
    val path: String = RAFT_DEFAULT_PATH,
    val bridgeToken: String = "",
    val runtimeSession: String = RAFT_DEFAULT_RUNTIME_SESSION,
    val maxBodyBytes: Int = RAFT_DEFAULT_MAX_BODY_BYTES
) {
    companion object {
        fun fromExtra(extra: Map<String, Any?>): RaftAdapterConfig = RaftAdapterConfig(
            host = extraString(extra, "host") ?: RAFT_DEFAULT_HOST,
            port = extraInt(extra, "port", RAFT_DEFAULT_PORT),
            path = extraString(extra, "path")?.trim()?.ifEmpty { RAFT_DEFAULT_PATH } ?: RAFT_DEFAULT_PATH,
            bridgeToken = extraString(extra, "bridge_token").orEmpty().trim(),
            runtimeSession = extraString(extra, "runtime_session") ?: RAFT_DEFAULT_RUNTIME_SESSION,
            maxBodyBytes = extraInt(extra, "max_body_bytes", RAFT_DEFAULT_MAX_BODY_BYTES)
        )
    }
}

/** Wake/activity endpoint ka jawab — HTTP status + JSON body. */
data class RaftEndpointResult(val status: Int, val body: JsonObject)

/** Asal `_has_content_field` — payload me koi content field ho toh true (wake reject). Keys ko recursively scan karta hai (nested dict/array bhi). */
fun raftHasContentField(payload: JsonObject): Boolean {
    fun scan(element: kotlinx.serialization.json.JsonElement): Boolean {
        return when (element) {
            is JsonObject -> element.entries.any { (k, v) ->
                k.lowercase() in RAFT_CONTENT_FIELDS || scan(v)
            }
            is JsonArray -> element.any { scan(it) }
            else -> false
        }
    }
    return scan(payload)
}

/** Asal `_error_response` — `{"error": ..., "runtimeSession": ...}`. */
fun raftErrorResponse(error: String, status: Int, runtimeSession: String = RAFT_DEFAULT_RUNTIME_SESSION): RaftEndpointResult =
    RaftEndpointResult(status, buildJsonObject {
        put("ok", false)
        put("error", error)
        put("runtimeSession", runtimeSession)
    })

/** Asal ActivityQueue — cap 500, purana nikal kar naya daalo; nikale gaye events gino (drain response me `dropped`). */
class RaftActivityQueue(private val cap: Int = RAFT_DEFAULT_ACTIVITY_QUEUE_CAP) {
    private val deque = ArrayDeque<JsonObject>()
    private var droppedTotal = 0
    val size: Int get() = synchronized(deque) { deque.size }

    fun push(event: JsonObject) {
        synchronized(deque) {
            while (deque.size >= cap) {
                deque.removeFirst()
                droppedTotal++
            }
            deque.addLast(event)
        }
    }

    fun drain(maxEvents: Int): Pair<List<JsonObject>, Int> {
        val out = mutableListOf<JsonObject>()
        synchronized(deque) {
            repeat(minOf(maxEvents, deque.size)) { out.add(deque.removeFirst()) }
            val dropped = droppedTotal
            droppedTotal = 0
            return out to dropped
        }
    }
}

/**
 * Asal `_validate_activity_event` — schema `raft-activity.v1` hona
 * chahiye; sirf allowed fields; scalar string `^[a-zA-Z0-9._:@/ -]+$`
 * aur ≤120 chars; `toolInput`/`toolOutput` 4096 chars par cap
 * (`truncated` flag ke saath); `status` ok|error. Galat ho toh null.
 */
fun raftValidateActivityEvent(value: JsonObject): JsonObject? {
    if (value["schema"]?.jsonPrimitive?.contentOrNull != RAFT_ACTIVITY_SCHEMA) return null
    if (value.keys.any { it !in RAFT_ACTIVITY_ALLOWED_FIELDS }) return null
    val scalarRe = Regex("^[a-zA-Z0-9._:@/ -]+$")
    val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
    for ((k, v) in value) {
        when (k) {
            "toolInput", "toolOutput" -> {
                val text = v.jsonPrimitive.contentOrNull.orEmpty()
                if (text.length > RAFT_ACTIVITY_CONTENT_CAP) {
                    out[k] = JsonPrimitive(text.take(RAFT_ACTIVITY_CONTENT_CAP))
                    val flag = if (k == "toolInput") "toolInputTruncated" else "toolOutputTruncated"
                    out[flag] = JsonPrimitive(true)
                } else {
                    out[k] = v
                }
            }
            "status" -> {
                val s = v.jsonPrimitive.contentOrNull
                if (s != null && s !in setOf("ok", "error")) return null
                out[k] = v
            }
            "toolInputTruncated", "toolOutputTruncated", "truncated" -> out[k] = v
            "durationMs" -> out[k] = v
            else -> {
                val s = v.jsonPrimitive.contentOrNull
                if (s != null && (s.length > RAFT_MAX_SCALAR_LENGTH || !scalarRe.matches(s))) return null
                out[k] = v
            }
        }
    }
    val name = value["hookEventName"]?.jsonPrimitive?.contentOrNull
        ?: value["event"]?.jsonPrimitive?.contentOrNull
    if (name.isNullOrEmpty()) return null
    return JsonObject(out)
}

/** Asal `_spawn_bridge` ka command — host par chalane ke liye argv (Android par spawn nahi hota). Env: `RAFT_PROFILE` + `RAFT_CHANNEL_TOKEN=<bridge token>`. */
fun raftBridgeCommand(profile: String, host: String, port: Int, path: String): List<String> =
    listOf(
        "raft", "--profile", profile, "agent", "bridge",
        "--wake-adapter", "wake-channel",
        "--wake-channel-endpoint", "http://$host:$port$path"
    )

class RaftAdapter(
    private val config: RaftAdapterConfig,
    /** Wake milne par gateway session pipeline me inject karne wala handler (HermesApp wiring). */
    private val onWake: ((deliveryId: String, payload: JsonObject) -> Boolean)? = null
) {
    private val activityQueue = RaftActivityQueue()
    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set
    /** Asal `connect()` ka token hissa — token na ho toh auto-generate. */
    var bridgeToken: String = config.bridgeToken
        private set

    /**
     * Asal `connect()` — token auto-generate, endpoint ready. Asal me
     * yaha aiohttp server + bridge spawn hota tha; Android par sirf
     * ready state — route HermesApp (Ktor) serve karega.
     */
    fun connect(): Boolean {
        if (bridgeToken.isEmpty()) {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            bridgeToken = bytes.joinToString("") { "%02x".format(it) }
            Log.i("RaftAdapter", "Auto-generated bridge token")
        }
        state = PlatformConnectionState.CONNECTED
        return true
    }

    fun disconnect() {
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Asal `_authorized` — header `x-raft-bridge-token` ka raw value hi token hai (koi `Bearer` prefix nahi), constant-time compare. */
    fun isAuthorized(bridgeTokenHeader: String?): Boolean {
        if (bridgeToken.isEmpty()) return false
        val token = bridgeTokenHeader?.trim().orEmpty()
        if (token.isEmpty()) return false
        return java.security.MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8), bridgeToken.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Asal `_handle_wake` — POST `/wake`. Auth 401, body cap 413,
     * JSON 400, content field 400, handler na ho 503, kamyab 202.
     * `rawBody` bytes hain (size cap ke liye).
     */
    fun handleWake(authHeader: String?, rawBody: ByteArray): RaftEndpointResult {
        if (!isAuthorized(authHeader)) return raftErrorResponse("unauthorized", 401, config.runtimeSession)
        if (rawBody.size > config.maxBodyBytes) return raftErrorResponse("payload_too_large", 413, config.runtimeSession)
        val text = runCatching { String(rawBody, Charsets.UTF_8) }.getOrElse { "" }
        val payload = if (text.isBlank()) JsonObject(emptyMap()) else runCatching {
            PlatformJson.parseToJsonElement(text) as? JsonObject
        }.getOrNull() ?: return raftErrorResponse("invalid_json", 400, config.runtimeSession)
        if (raftHasContentField(payload)) return raftErrorResponse("content_not_allowed", 400, config.runtimeSession)
        val handler = onWake
        if (handler == null) {
            Log.w("RaftAdapter", "Wake received before gateway message handler was attached")
            return RaftEndpointResult(503, buildJsonObject {
                put("ok", false)
                put("error", "not_ready")
                put("runtimeSession", config.runtimeSession)
            })
        }
        val deliveryId = RAFT_WAKE_ID_KEYS.firstNotNullOfOrNull { key ->
            payload[key]?.jsonPrimitive?.contentOrNull
        } ?: "raft-wake-${System.currentTimeMillis()}"
        val ok = runCatching { handler(deliveryId, payload) }.getOrDefault(false)
        if (!ok) {
            return RaftEndpointResult(503, buildJsonObject {
                put("ok", false)
                put("error", "not_ready")
                put("runtimeSession", config.runtimeSession)
            })
        }
        return RaftEndpointResult(202, buildJsonObject {
            put("ok", true)
            put("runtimeSession", config.runtimeSession)
        })
    }

    /** Asal `_handle_activity` — POST `/activity`, event queue me daalo, 202. */
    fun handleActivity(authHeader: String?, rawBody: ByteArray): RaftEndpointResult {
        if (!isAuthorized(authHeader)) return raftErrorResponse("unauthorized", 401, config.runtimeSession)
        if (rawBody.size > config.maxBodyBytes) return raftErrorResponse("payload_too_large", 413, config.runtimeSession)
        val text = runCatching { String(rawBody, Charsets.UTF_8) }.getOrElse { "" }
        val event = runCatching { PlatformJson.parseToJsonElement(text) as? JsonObject }
            .getOrNull() ?: return raftErrorResponse("invalid_json", 400, config.runtimeSession)
        return try {
            raftValidateActivityEvent(event)
                ?: return raftErrorResponse("invalid_activity_event", 400, config.runtimeSession)
            activityQueue.push(event)
            RaftEndpointResult(202, buildJsonObject { put("ok", true) })
        } catch (e: Exception) {
            raftErrorResponse(e.message ?: "bad_request", 400, config.runtimeSession)
        }
    }

    /** Asal `_handle_activity_drain` — GET `/activity/drain?max=200`, `{"schema":"raft-activity-drain.v1","events":[...],"dropped":n}`. */
    fun handleActivityDrain(authHeader: String?, maxEvents: Int = 200): RaftEndpointResult {
        if (!isAuthorized(authHeader)) return raftErrorResponse("unauthorized", 401, config.runtimeSession)
        val (events, dropped) = activityQueue.drain(maxEvents.coerceIn(1, 1000))
        return RaftEndpointResult(200, buildJsonObject {
            put("schema", RAFT_ACTIVITY_DRAIN_SCHEMA)
            put("events", kotlinx.serialization.json.JsonArray(events))
            put("dropped", dropped)
        })
    }

    /** Asal `_handle_health` — `{status: ok, platform: raft, ...}`. */
    fun handleHealth(): RaftEndpointResult = RaftEndpointResult(200, buildJsonObject {
        put("status", "ok")
        put("platform", "raft")
        put("runtimeSession", config.runtimeSession)
        put("activity", buildJsonObject {
            put("queueSize", activityQueue.size)
            put("endpoint", "/activity")
            put("drainEndpoint", "/activity/drain")
        })
    })

    /** Asal `report_activity` — session lifecycle hook se event queue me daalo. */
    fun reportActivity(event: JsonObject) {
        runCatching {
            raftValidateActivityEvent(event)?.let { activityQueue.push(it) }
        }
    }

    /** Asal `send()` — no-op; agent Raft ko jawab Raft CLI se deta hai. Hamesha success. */
    fun send(chatId: String, content: String): Boolean {
        Log.d("RaftAdapter", "adapter send is a no-op; agent delivers via raft CLI")
        return true
    }

    /** Asal `get_chat_info`. */
    fun getChatInfo(chatId: String): Map<String, String> =
        mapOf("name" to "raft/$chatId", "type" to "raft")

    /** Wake event ka text — asal `_WAKE_PROMPT` (gateway session me inject hota hai). */
    fun wakePrompt(): String = RAFT_WAKE_PROMPT
}
