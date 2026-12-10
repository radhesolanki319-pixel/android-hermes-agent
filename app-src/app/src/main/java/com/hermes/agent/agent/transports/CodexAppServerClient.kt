package com.hermes.agent.agent.transports

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Taar par JSON likhne/padhne wala saajha Json (asal json.dumps/loads ka roop). */
internal val CodexWireJson = Json { ignoreUnknownKeys = true }

/** Codex app-server ki JSON-RPC galti (asal CodexAppServerError). */
open class CodexAppServerException(
    val code: Int,
    override val message: String,
    val data: JsonElement? = null,
) : RuntimeException(message) {
    override fun toString(): String = "codex app-server error $code: $message"
}

/**
 * Taar hi chala gaya — bhejna fail ya connection band (asal
 * CodexAppServerTransportError). Session isey alag pehchanta hai taaki
 * session retire ho, program ki galtiyon se alag.
 */
class CodexAppServerTransportException(message: String) :
    CodexAppServerException(TRANSPORT_LOST_CODE, message) {
    override fun toString(): String = message

    companion object {
        const val TRANSPORT_LOST_CODE = -32000
    }
}

/** Ek request ka samay khatm (asal Python ki TimeoutError wali jagah). */
class CodexAppServerTimeoutException(method: String, timeoutSeconds: Double) :
    RuntimeException("codex app-server method '$method' timed out after ${timeoutSeconds}s")

/** Asal MIN_CODEX_VERSION — app-server protocol ke liye kam se kam codex 0.125. */
val MIN_CODEX_VERSION: Triple<Int, Int, Int> = Triple(0, 125, 0)

/** `codex --version` ke output ("codex-cli 0.130.0 ...") ko (major, minor, patch) me badlo. */
fun parseCodexVersion(output: String?): Triple<Int, Int, Int>? {
    val match = Regex("""(\d+)\.(\d+)\.(\d+)""").find(output ?: "") ?: return null
    return Triple(
        match.groupValues[1].toInt(),
        match.groupValues[2].toInt(),
        match.groupValues[3].toInt(),
    )
}

/**
 * Codex app-server ka JSON-RPC 2.0 client — asal
 * agent/transports/codex_app_server.py ka wafadar Android port.
 *
 * Taar wahi hai: ek line/frame me ek JSON object; `initialize` handshake ke
 * baad `thread/start` + `turn/start`, beech me streaming notifications aur
 * server-initiated requests (approvals). Fark sirf itna hai: asal client
 * subprocess ke stdio par chalta tha, yeh CodexTransport par chalta hai
 * (host par chal raha app-server). Koi endpoint na ho toh pehli koshish par
 * hi saaf transport error — nakli session kabhi nahi banta.
 *
 * Ek reader-dispatch: replies pending requests ko, baaki messages ko unke
 * queues ko. Session in queues ko poll karta hai, bilkul asal ki tarah.
 */
class CodexAppServerClient(
    private val transport: CodexTransport,
) {
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
    private val notifications = Channel<JsonObject>(Channel.UNLIMITED)
    private val serverRequests = Channel<JsonObject>(Channel.UNLIMITED)

    // Asal stderr buffer ka Android roop: remote transport par process stderr
    // nahi milta, isliye yaha transport ki diagnostics aur non-JSON wire
    // lines jama hoti hain (500 line ki seema, asal ki tarah).
    private val diagnosticsLock = Any()
    private val diagnostics = ArrayDeque<String>()

    private val connectMutex = Mutex()

    @Volatile private var started = false

    @Volatile var isClosed: Boolean = false
        private set

    private var initialized = false

    private val transportListener = object : CodexTransport.Listener {
        override fun onMessage(text: String) = dispatchWire(text)

        override fun onClosed(reason: String?) {
            // Taar band = koi jawab nahi aayega: intezaar kar rahe requests ko
            // abhi fail karo, unke apne timeout ka intezaar mat karao (asal
            // _read_stdout ke EOF wala vyavhaar).
            failPendingRequests("codex app-server connection closed")
        }
    }

    /** Connection kholo (pehli zaroorat par apne aap bhi khulta hai). */
    suspend fun ensureConnected() {
        if (started) return
        connectMutex.withLock {
            if (started) return
            if (isClosed) throw CodexAppServerTransportException("codex app-server client is closed")
            transport.listener = transportListener
            try {
                transport.connect()
            } catch (e: CodexAppServerTransportException) {
                throw e
            } catch (e: Exception) {
                throw CodexAppServerTransportException("codex app-server connection failed: ${e.message}")
            }
            started = true
        }
    }

    /**
     * `initialize` + `initialized` bhejo; server ka InitializeResponse wapas.
     * Dobara bulane par galti (asal "already initialized").
     */
    suspend fun initialize(
        clientName: String = "hermes",
        clientTitle: String = "Hermes Agent",
        clientVersion: String = "0.1",
        capabilities: JsonObject = JsonObject(emptyMap()),
        timeoutSeconds: Double = 10.0,
    ): JsonObject {
        if (initialized) throw IllegalStateException("already initialized")
        val params = buildJsonObject {
            put(
                "clientInfo",
                buildJsonObject {
                    put("name", clientName)
                    put("title", clientTitle)
                    put("version", clientVersion)
                },
            )
            put("capabilities", capabilities)
        }
        val result = request("initialize", params, timeoutSeconds)
        notify("initialized")
        initialized = true
        return result
    }

    /**
     * Request bhejo aur `result` ka intezaar karo; `error` par
     * CodexAppServerException, samay khatm par CodexAppServerTimeoutException,
     * taar tutne par CodexAppServerTransportException.
     */
    suspend fun request(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutSeconds: Double = 30.0,
    ): JsonObject {
        ensureConnected()
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        try {
            sendMessage(
                buildJsonObject {
                    put("id", JsonPrimitive(id))
                    put("method", method)
                    put("params", params)
                },
            )
        } catch (e: CodexAppServerTransportException) {
            pending.remove(id)
            throw e
        }
        val msg = try {
            withTimeoutOrNull((timeoutSeconds * 1000).toLong()) { deferred.await() }
        } catch (e: CancellationException) {
            pending.remove(id)
            throw e
        }
        if (msg == null) {
            pending.remove(id)
            throw CodexAppServerTimeoutException(method, timeoutSeconds)
        }
        val error = msg["error"]
        if (error is JsonObject) {
            val code = error["code"]?.jsonPrimitive?.intOrNull ?: -1
            val message = error["message"]?.jsonPrimitive?.contentOrNull ?: ""
            throw CodexAppServerException(code, message, error["data"])
        }
        val result = msg["result"]
        return result as? JsonObject ?: JsonObject(emptyMap())
    }

    /** JSON-RPC notification bhejo (koi id nahi, koi jawab nahi). */
    suspend fun notify(method: String, params: JsonObject = JsonObject(emptyMap())) {
        ensureConnected()
        sendMessage(
            buildJsonObject {
                put("method", method)
                put("params", params)
            },
        )
    }

    /** Server-initiated request ka jawab (jaise approval prompts). */
    suspend fun respond(requestId: JsonElement, result: JsonObject) {
        ensureConnected()
        sendMessage(
            buildJsonObject {
                put("id", requestId)
                put("result", result)
            },
        )
    }

    /** Server-initiated request ka error jawab. */
    suspend fun respondError(requestId: JsonElement, code: Int, message: String, data: JsonElement? = null) {
        ensureConnected()
        sendMessage(
            buildJsonObject {
                put("id", requestId)
                put(
                    "error",
                    buildJsonObject {
                        put("code", code)
                        put("message", message)
                        if (data != null) put("data", data)
                    },
                )
            },
        )
    }

    /** Agla streaming notification, ya samay khatm par null (0 = turant). */
    suspend fun takeNotification(timeoutSeconds: Double = 0.0): JsonObject? =
        take(notifications, timeoutSeconds)

    /** Agla server-initiated request (jaise exec/applyPatch approval), ya null. */
    suspend fun takeServerRequest(timeoutSeconds: Double = 0.0): JsonObject? =
        take(serverRequests, timeoutSeconds)

    private suspend fun take(channel: Channel<JsonObject>, timeoutSeconds: Double): JsonObject? {
        if (timeoutSeconds <= 0.0) return channel.tryReceive().getOrNull()
        return withTimeoutOrNull((timeoutSeconds * 1000).toLong()) { channel.receive() }
    }

    /** Diagnostics buffer ki aakhri n lines (error reports ke liye; asal stderr_tail). */
    fun stderrTail(n: Int = 20): List<String> = synchronized(diagnosticsLock) {
        diagnostics.takeLast(n)
    }

    /** Server zinda hai ya nahi. */
    fun isAlive(): Boolean = !isClosed && transport.isOpen

    /**
     * Client band karo: pending requests turant transport error se fail,
     * phir taar band. Asal close() subprocess tree ko bhi saaf karta tha;
     * remote server host ki sampatti hai, use yaha se band nahi kiya jata.
     */
    fun close() {
        if (isClosed) return
        isClosed = true
        failPendingRequests("codex app-server client is closing")
        try { transport.close() } catch (_: Exception) { }
    }

    private fun failPendingRequests(reason: String) {
        if (pending.isEmpty()) return
        val stuck = pending.values.toList()
        pending.clear()
        val error = CodexAppServerTransportException(reason)
        for (deferred in stuck) deferred.completeExceptionally(error)
    }

    private suspend fun sendMessage(obj: JsonObject) {
        if (isClosed) throw CodexAppServerTransportException("codex app-server client is closed")
        val line = CodexWireJson.encodeToString(JsonElement.serializer(), obj)
        try {
            transport.send(line)
        } catch (e: CodexAppServerTransportException) {
            throw e
        } catch (e: Exception) {
            throw CodexAppServerTransportException(
                "codex app-server connection closed unexpectedly: ${e.message}",
            )
        }
    }

    private fun dispatchWire(text: String) {
        val element = try {
            CodexWireJson.parseToJsonElement(text)
        } catch (e: Exception) {
            appendDiagnostic("<non-json on wire> ${text.take(200)}")
            return
        }
        if (element !is JsonObject) {
            appendDiagnostic("<non-json on wire> ${text.take(200)}")
            return
        }
        dispatch(element)
    }

    private fun dispatch(msg: JsonObject) {
        val id = msg["id"]
        val isReply = id != null && id !is JsonNull && (msg.containsKey("result") || msg.containsKey("error"))
        if (isReply) {
            val key = (id as? JsonPrimitive)?.longOrNull
            val deferred = if (key != null) pending.remove(key) else null
            deferred?.complete(msg)
            return
        }
        if (msg.containsKey("method")) {
            if (id != null && id !is JsonNull) {
                serverRequests.trySend(msg)
            } else {
                notifications.trySend(msg)
            }
        }
    }

    private fun appendDiagnostic(line: String) {
        synchronized(diagnosticsLock) {
            diagnostics.addLast(line)
            while (diagnostics.size > 500) diagnostics.removeFirst()
        }
    }
}
