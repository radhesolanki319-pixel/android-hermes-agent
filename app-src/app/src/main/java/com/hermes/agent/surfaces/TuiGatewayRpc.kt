package com.hermes.agent.surfaces

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * TUI gateway ka JSON-RPC adapter — PARITY_LIST §11 (TUI gateway).
 *
 * Asal roop: `tui_gateway/` — JSON-RPC 2.0 backend jo TUI aur
 * desktop app ko khilata hai (`tui_gateway/server.py`,
 * `rpc_dispatch.py`, `contracts/`). Wire ka aakaar:
 * - Request: {"jsonrpc":"2.0","id":...,"method":"session.create",
 *   "params":{...}}
 * - Response: {"jsonrpc":"2.0","id":...,"result":...} ya
 *   "error":{"code":...,"message":...}
 * - Event (server -> client, bina id): {"jsonrpc":"2.0",
 *   "method":"event","params":{"type":"message.delta",
 *   "session_id":...,"payload":{...},"seq":N}} — har session ka
 *   apna badhta seq; `session.events.since` se replay hota hai
 *   (`tui_gateway/event_replay.py`).
 * - Server -> client request (masalan approval): id
 *   "srq-<12 hex>" ke saath asal JSON-RPC request frame; client
 *   response frame se jawab deta hai
 *   (`tui_gateway/server_requests.py`).
 *
 * Android roop: app ke andar wahi protocol ek adapter ke roop
 * me — ChatActivity seedha agent se baat karti hai, par koi bhi
 * JSON-RPC graahak (desktop-style client, test harness, doosri
 * app screen) is adapter se wahi method/event sataah pa sakta
 * hai jo asal gateway deta hai. Method sirf utne hain jitne
 * [TuiGatewayBackend] seam ke peeche asal kaam hai; jo method
 * darj hi nahi, uspar asal jaisa -32601 (method not found)
 * aata hai — nakli natija kabhi nahi.
 */
object TuiRpcCodes {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
}

/** Method handler ki galti — code ke saath wire par jati hai. */
class TuiRpcException(val code: Int, message: String) : Exception(message)

/** Gateway events ke naam (asal `tui_gateway/contracts/events.py`). */
object TuiEventNames {
    const val GATEWAY_READY = "gateway.ready"
    const val ERROR = "error"
    const val NOTICE = "notice"
    const val STATUS_UPDATE = "status.update"
    const val MESSAGE_START = "message.start"
    const val MESSAGE_DELTA = "message.delta"
    const val MESSAGE_INTERIM = "message.interim"
    const val MESSAGE_COMPLETE = "message.complete"
    const val REASONING_DELTA = "reasoning.delta"
    const val REASONING_AVAILABLE = "reasoning.available"
    const val THINKING_DELTA = "thinking.delta"
    const val TOOL_START = "tool.start"
    const val TOOL_GENERATING = "tool.generating"
    const val TOOL_COMPLETE = "tool.complete"
    const val SESSION_INFO = "session.info"
    const val SESSION_TITLE = "session.title"
    const val SESSION_USAGE = "session.usage"
    const val SESSIONS_CHANGED = "sessions.changed"
    const val CRON_CHANGED = "cron.changed"
    const val TODO_UPDATED = "todo.updated"
}

/** Backend se bahar jane wala event — dispatcher ispar seq lagata hai. */
fun interface TuiEventSink {
    fun emit(sessionId: String, type: String, payload: JsonObject?)
}

/**
 * Gateway ke peeche ka asal kaam — wiring par HermesAgent,
 * SessionManager, HermesConfig, SlashDispatch aur ToolRegistry
 * se bhar jayega. Har method ka default roop -32601 hai (asal
 * gateway me jo method darj nahi, waisa hi) — jo hissa app me
 * hai hi nahi, woh nakli natija nahi dega.
 */
interface TuiGatewayBackend {
    suspend fun capabilities(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "gateway.capabilities not available")

    suspend fun createSession(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.create not available")

    suspend fun listSessions(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.list not available")

    suspend fun activeSessions(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.active_list not available")

    suspend fun sessionHistory(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.history not available")

    suspend fun sessionInfo(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.info not available")

    suspend fun sessionUsage(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.usage not available")

    suspend fun setSessionTitle(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.title not available")

    suspend fun deleteSession(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.delete not available")

    suspend fun closeSession(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.close not available")

    suspend fun interruptSession(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.interrupt not available")

    suspend fun steerSession(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.steer not available")

    suspend fun compressSession(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.compress not available")

    suspend fun branchSession(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "session.branch not available")

    suspend fun submitPrompt(params: JsonObject, events: TuiEventSink): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "prompt.submit not available")

    suspend fun dispatchSlash(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "slash.exec not available")

    suspend fun completeSlash(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "complete.slash not available")

    suspend fun completePath(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "complete.path not available")

    suspend fun getConfig(params: JsonObject): JsonElement =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "config.get not available")

    suspend fun setConfig(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "config.set not available")

    suspend fun showConfig(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "config.show not available")

    suspend fun listTools(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "tools.list not available")

    suspend fun listToolsets(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "toolsets.list not available")

    suspend fun modelOptions(params: JsonObject): JsonObject =
        throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "model.options not available")

    /** Dispatcher ke paas darj na ho toh server-request ka jawab yaha do. */
    fun onServerRequestAnswer(id: String, result: JsonElement?, error: JsonObject?): Boolean = false
}

/**
 * Per-session event diary: badhta seq + replay ring
 * (`tui_gateway/event_replay.py` ka kaam — frame par seq lagana
 * aur `session.events.since` ke liye purane frames bachana).
 */
class TuiEventLog(private val capacityPerSession: Int = 500) {
    private val seqBySession = mutableMapOf<String, Long>()
    private val ringBySession = mutableMapOf<String, ArrayDeque<JsonObject>>()

    @Synchronized
    fun stamp(sessionId: String, type: String, payload: JsonObject?): JsonObject {
        val seq = (seqBySession[sessionId] ?: 0L) + 1L
        seqBySession[sessionId] = seq
        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "event")
            put("params", buildJsonObject {
                put("type", type)
                put("session_id", sessionId)
                if (payload != null) put("payload", payload)
                put("seq", seq)
            })
        }
        val ring = ringBySession.getOrPut(sessionId) { ArrayDeque() }
        ring.addLast(frame)
        while (ring.size > capacityPerSession) ring.removeFirst()
        return frame
    }

    @Synchronized
    fun lastSeq(sessionId: String): Long = seqBySession[sessionId] ?: 0L

    /** [sinceSeq] ke baad wale frames (replay). */
    @Synchronized
    fun since(sessionId: String, sinceSeq: Long): List<JsonObject> {
        val ring = ringBySession[sessionId] ?: return emptyList()
        return ring.filter { frame ->
            val params = frame["params"] as? JsonObject
            val seq = (params?.get("seq") as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
            seq > sinceSeq
        }
    }
}

/** Frame banane/padhne ke chhote auzaar (asal wire aakaar). */
object TuiRpcFrames {
    val json = Json { ignoreUnknownKeys = true }

    fun encode(frame: JsonObject): String =
        Json.encodeToString(JsonElement.serializer(), frame)

    fun response(id: JsonElement?, result: JsonElement): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonNull)
        put("result", result)
    }

    fun error(id: JsonElement?, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonNull)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }

    fun serverRequest(id: String, method: String, sessionId: String, params: JsonObject): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", buildJsonObject {
                put("session_id", sessionId)
                for ((k, v) in params) put(k, v)
            })
        }
}

/** Params se session_id nikalo; na mile toh -32602. */
fun JsonObject.requireSessionId(): String {
    val sid = (this["session_id"] as? JsonPrimitive)?.contentOrNull
    if (sid.isNullOrBlank()) {
        throw TuiRpcException(TuiRpcCodes.INVALID_PARAMS, "session_id is required")
    }
    return sid
}

/**
 * JSON-RPC dispatcher: ek frame lo, jawab do (ya event chalao).
 *
 * [transport] bahar jane wale frames (events + server requests)
 * likhta hai; request ke jawab [handleFrame] ke return se aate
 * hain (asal stdio roop me dono ek hi pipe par jate hain —
 * wiring dono ko ek jagah jod sakti hai).
 */
class TuiGatewayDispatcher(
    private val backend: TuiGatewayBackend,
    private val transport: (String) -> Unit,
    private val idGenerator: () -> String = {
        "srq-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12)
    }
) {
    val eventLog = TuiEventLog()

    private val pendingServerRequests =
        mutableMapOf<String, (result: JsonElement?, error: JsonObject?) -> Unit>()

    private val eventSink = TuiEventSink { sessionId, type, payload ->
        val frame = eventLog.stamp(sessionId, type, payload)
        transport(TuiRpcFrames.encode(frame))
    }

    /** Backend ke liye event bhejne ka raasta (seq + diary ke saath). */
    fun events(): TuiEventSink = eventSink

    /**
     * Server -> client request bhejo (masalan approval). Jawab
     * [handleFrame] par response frame bankar aayega aur
     * [onResult] chalega. Wapas request id milti hai.
     */
    fun sendServerRequest(
        method: String,
        sessionId: String,
        params: JsonObject,
        onResult: (result: JsonElement?, error: JsonObject?) -> Unit
    ): String {
        val id = idGenerator()
        synchronized(pendingServerRequests) { pendingServerRequests[id] = onResult }
        transport(TuiRpcFrames.encode(TuiRpcFrames.serverRequest(id, method, sessionId, params)))
        return id
    }

    /**
     * Ek aaya hua frame sambhalo. Request ho toh jawab frame ki
     * string wapas; notification/response ho toh null.
     */
    suspend fun handleFrame(text: String): String? {
        val parsed: JsonObject = try {
            TuiRpcFrames.json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            return TuiRpcFrames.encode(TuiRpcFrames.error(null, TuiRpcCodes.PARSE_ERROR, "parse error"))
        }
        val method = (parsed["method"] as? JsonPrimitive)?.contentOrNull
        val id = parsed["id"]
        if (method != null) {
            val params = (parsed["params"] as? JsonObject) ?: JsonObject(emptyMap())
            if (id == null) {
                // Notification — jawab nahi banta, galti bhi chup.
                try {
                    dispatch(method, params)
                } catch (e: Exception) {
                    // Notification ki galti wire par nahi jati.
                }
                return null
            }
            return try {
                val result = dispatch(method, params)
                TuiRpcFrames.encode(TuiRpcFrames.response(id, result))
            } catch (e: TuiRpcException) {
                TuiRpcFrames.encode(TuiRpcFrames.error(id, e.code, e.message ?: "error"))
            } catch (e: Exception) {
                TuiRpcFrames.encode(
                    TuiRpcFrames.error(id, TuiRpcCodes.INTERNAL_ERROR, e.message ?: "internal error")
                )
            }
        }
        if (id != null && (parsed.containsKey("result") || parsed.containsKey("error"))) {
            // Server-request ka jawab.
            val idText = (id as? JsonPrimitive)?.contentOrNull ?: return null
            val result = parsed["result"]
            val error = parsed["error"] as? JsonObject
            val callback = synchronized(pendingServerRequests) { pendingServerRequests.remove(idText) }
            if (callback != null) {
                callback(result, error)
            } else {
                backend.onServerRequestAnswer(idText, result, error)
            }
            return null
        }
        return TuiRpcFrames.encode(
            TuiRpcFrames.error(id, TuiRpcCodes.INVALID_REQUEST, "invalid request")
        )
    }

    private suspend fun dispatch(method: String, params: JsonObject): JsonElement {
        return when (method) {
            "gateway.capabilities" -> backend.capabilities(params)
            "session.create" -> backend.createSession(params)
            "session.list" -> backend.listSessions(params)
            "session.active_list" -> backend.activeSessions(params)
            "session.history" -> backend.sessionHistory(params)
            "session.info" -> backend.sessionInfo(params)
            "session.usage" -> backend.sessionUsage(params)
            "session.title" -> backend.setSessionTitle(params)
            "session.delete" -> backend.deleteSession(params)
            "session.close" -> backend.closeSession(params)
            "session.interrupt" -> backend.interruptSession(params)
            "session.steer" -> backend.steerSession(params)
            "session.compress" -> backend.compressSession(params)
            "session.branch" -> backend.branchSession(params)
            "session.events.since" -> eventsSince(params)
            "prompt.submit" -> backend.submitPrompt(params, eventSink)
            "slash.exec", "command.dispatch" -> backend.dispatchSlash(params)
            "complete.slash" -> backend.completeSlash(params)
            "complete.path" -> backend.completePath(params)
            "config.get" -> backend.getConfig(params)
            "config.set" -> backend.setConfig(params)
            "config.show" -> backend.showConfig(params)
            "tools.list" -> backend.listTools(params)
            "toolsets.list" -> backend.listToolsets(params)
            "model.options" -> backend.modelOptions(params)
            else -> throw TuiRpcException(TuiRpcCodes.METHOD_NOT_FOUND, "method not found: $method")
        }
    }

    private fun eventsSince(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        val since = (params["since_seq"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: (params["since"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: 0L
        val events = eventLog.since(sessionId, since)
        return buildJsonObject {
            put("session_id", sessionId)
            put("last_seq", eventLog.lastSeq(sessionId))
            put("events", kotlinx.serialization.json.JsonArray(events))
        }
    }
}
