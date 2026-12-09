package com.hermes.agent.acp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ACP bridge entry — asal `entry.py` ka Android roop.
 *
 * Asal: editor `python -m acp_adapter` ko stdio subprocess ki tarah
 * chalata hai (stdout sirf JSON-RPC ke liye, logs stderr par).
 *
 * Android par editor app ka subprocess spawn nahi kar sakta, isliye
 * bridge app ke foreground service ke andar loopback TCP server ki
 * tarah chalta hai: 127.0.0.1 par NDJSON JSON-RPC, wahi protocol,
 * wahi methods. Desktop editor `adb reverse` (ya same-WiFi loopback)
 * se judta hai.
 *
 * Auth: stdio form process boundary par bharosa karta tha; TCP par
 * pehli line me bridge token chahiye hota hai (har launch par naya
 * token, Keystore me + app me dikhta hai). Galat/khaali token par
 * connection turant band hoti hai — fail-closed.
 *
 * Flags (asal --version/--check/--setup ka roop):
 * - version(): Hermes version string.
 * - check(): self-test — server banta hai, fake agent se session
 *   lifecycle chalta hai, report milti hai.
 * - setup: Android par terminal setup nahi hota — provider setup app
 *   ki Settings screen se hota hai (auth method id wahi `hermes-setup`).
 */
object AcpEntry {

    /** Bridge token ka pehli line wala shape: `{"token": "..."}`. */
    const val TOKEN_LINE_KEY = "token"

    /** Loopback server ka default port (0 = OS ephemeral port chunta hai). */
    const val DEFAULT_PORT = 0

    /** Log ka seam — app android.util.Log se jodti hai, harness stderr se. */
    fun interface Logger {
        fun log(level: String, tag: String, message: String)
    }

    val STDERR_LOGGER: Logger = Logger { level, tag, message ->
        System.err.println("[$level] $tag: $message")
    }

    /** Naya bridge token banao (har launch par naya). */
    fun newBridgeToken(): String = UUID.randomUUID().toString()

    /**
     * Pehli line se token nikalo — `{"token": "..."}` ho toh token,
     * warna null. JSON-RPC line pehle aaye toh bhi null (fail-closed).
     */
    fun parseTokenLine(line: String): String? {
        val element = try {
            AcpJsonRpc.json.parseToJsonElement(line)
        } catch (e: Exception) {
            return null
        }
        if (element !is JsonObject) return null
        if (element["jsonrpc"] != null) return null
        return element[TOKEN_LINE_KEY]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
    }

    /**
     * Loopback TCP bridge — ek client ek baar me (ACP single-client hai).
     * Har line server ko jati hai, har jawab socket par wapas aata hai.
     * `onReady` me asal port milta hai (ephemeral ho toh bhi).
     */
    class LoopbackServer(
        private val server: AcpServer,
        private val bridgeToken: String,
        private val port: Int = DEFAULT_PORT,
        private val logger: Logger = STDERR_LOGGER,
    ) {
        private var socket: ServerSocket? = null
        private var clientSocket: Socket? = null
        private val running = AtomicBoolean(false)
        private var acceptThread: Thread? = null

        /** Server chalao (blocking nahi — accept thread par). */
        fun start(onReady: ((Int) -> Unit)? = null) {
            if (running.getAndSet(true)) return
            val serverSocket = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
            socket = serverSocket
            onReady?.invoke(serverSocket.localPort)
            logger.log("INFO", "AcpEntry", "ACP bridge listening on 127.0.0.1:${serverSocket.localPort}")
            acceptThread = Thread({
                while (running.get()) {
                    try {
                        val client = serverSocket.accept()
                        serveClient(client)
                    } catch (e: Exception) {
                        if (running.get()) logger.log("WARN", "AcpEntry", "ACP accept failed: $e")
                    }
                }
            }, "acp-bridge-accept").apply { isDaemon = true; start() }
        }

        private fun serveClient(client: Socket) {
            synchronized(this) {
                clientSocket?.let {
                    try {
                        it.close()
                    } catch (e: Exception) {
                        // Purana client band karte samay galti — ignore.
                    }
                }
                clientSocket = client
            }
            Thread({
                var authed = false
                try {
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                    val writer = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))
                    val send: (String) -> Unit = { line ->
                        synchronized(writer) {
                            writer.write(line)
                            writer.write("\n")
                            writer.flush()
                        }
                    }
                    server.onConnect(send)
                    var line: String?
                    while (running.get()) {
                        line = reader.readLine() ?: break
                        if (!authed) {
                            val token = parseTokenLine(line)
                            if (token == null || token != bridgeToken) {
                                logger.log("WARN", "AcpEntry", "ACP bridge token mismatch — closing")
                                break
                            }
                            authed = true
                            continue
                        }
                        server.handleLine(line)
                    }
                } catch (e: Exception) {
                    logger.log("INFO", "AcpEntry", "ACP client disconnected: $e")
                } finally {
                    server.onDisconnect()
                    try {
                        client.close()
                    } catch (e: Exception) {
                        // Ignore.
                    }
                    synchronized(this) {
                        if (clientSocket == client) clientSocket = null
                    }
                }
            }, "acp-bridge-client").apply { isDaemon = true; start() }
        }

        /** Bridge band karo (sessions end hote hain). */
        fun stop() {
            if (!running.getAndSet(false)) return
            try {
                clientSocket?.close()
            } catch (e: Exception) {
                // Ignore.
            }
            try {
                socket?.close()
            } catch (e: Exception) {
                // Ignore.
            }
            acceptThread?.interrupt()
        }

        /** Chal raha port (start ke baad). */
        fun localPort(): Int = socket?.localPort ?: -1

        fun isRunning(): Boolean = running.get()
    }

    /**
     * Self-test — asal `--check`: server banta hai, auth methods bante
     * hain, aur fake agent factory se session lifecycle (new → prompt →
     * list) in-memory transport par chalta hai. Report me har check
     * PASS/FAIL hota hai.
     */
    suspend fun check(
        version: String = "0.1.0",
        logger: Logger = STDERR_LOGGER,
    ): String {
        val results = ArrayList<Pair<String, Boolean>>()
        fun record(name: String, ok: Boolean) {
            results += name to ok
            logger.log(if (ok) "INFO" else "ERROR", "AcpEntry", "check $name: ${if (ok) "PASS" else "FAIL"}")
        }
        try {
            val fakeFactory = AcpSessionManager.AcpAgentFactory { sessionId, cwd, model, _, _, _, _, _ ->
                FakeAgentHandle(sessionId = sessionId, model = model ?: "test-model")
            }
            val manager = AcpSessionManager(sessionDao = null, agentFactory = fakeFactory)
            val server = AcpServer(
                sessionManager = manager,
                providerDetector = AcpAuth.ProviderDetector { "test-provider" },
                version = version,
            )
            record("server-construct", true)
            val methods = AcpAuth.buildAuthMethods(AcpAuth.ProviderDetector { "test-provider" })
            record(
                "auth-methods-present",
                methods.any { it.id == "test-provider" } &&
                    methods.any { it.id == AcpAuth.TERMINAL_SETUP_AUTH_METHOD_ID },
            )
            val parsed = AcpJsonRpc.parseLine(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}"""
            )
            record("jsonrpc-parse", parsed?.method == "initialize")
            val error = AcpJsonRpc.errorResponse(null, AcpJsonRpc.METHOD_NOT_FOUND, "Method not found: ping")
            record("error-response-shape", error.contains("-32601"))
            val toolStart = AcpTools.buildToolStart("tc-0123456789ab", "read_file", mapOf("path" to "a.txt"))
            record("tool-start-build", toolStart["toolCallId"]?.jsonPrimitive?.contentOrNull == "tc-0123456789ab")
            val plan = AcpEvents.buildPlanUpdateFromTodoResult(
                """{"todos":[{"id":"1","content":"x","status":"completed"}]}"""
            )
            record("plan-from-todo", plan != null)
            val proposal = AcpEditApproval.buildEditProposal(
                "write_file",
                mapOf("path" to "/tmp/acp-check.txt", "content" to "hi"),
            )
            record("edit-proposal-build", proposal?.path == "/tmp/acp-check.txt")

            // In-memory transport par poora lifecycle: initialize →
            // new_session → prompt → list.
            val sent = ArrayList<String>()
            server.onConnect { line -> synchronized(sent) { sent += line } }
            server.handleLine("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}""")
            kotlinx.coroutines.delay(300)
            val initOk = synchronized(sent) {
                sent.any { it.contains("\"id\":1") && it.contains("hermes-agent") }
            }
            record("initialize-roundtrip", initOk)
            sent.clear()
            server.handleLine("""{"jsonrpc":"2.0","id":2,"method":"session/new","params":{"cwd":"."}}""")
            kotlinx.coroutines.delay(300)
            val newSessionLine = synchronized(sent) { sent.firstOrNull { it.contains("\"id\":2") } }
            val sessionId = newSessionLine?.let { line ->
                try {
                    val obj = AcpJsonRpc.json.parseToJsonElement(line) as JsonObject
                    (obj["result"] as? JsonObject)?.get("sessionId")?.jsonPrimitive?.contentOrNull
                } catch (e: Exception) {
                    null
                }
            }
            record("session-new-roundtrip", !sessionId.isNullOrEmpty())
            if (!sessionId.isNullOrEmpty()) {
                sent.clear()
                server.handleLine(
                    """{"jsonrpc":"2.0","id":3,"method":"session/prompt","params":{"sessionId":"$sessionId","prompt":[{"type":"text","text":"hello"}]}}"""
                )
                kotlinx.coroutines.delay(500)
                val promptOk = synchronized(sent) {
                    sent.any { it.contains("\"id\":3") && it.contains("end_turn") }
                }
                record("session-prompt-roundtrip", promptOk)
                val chunkSeen = synchronized(sent) {
                    sent.any { it.contains("agent_message_chunk") }
                }
                record("prompt-streamed-chunk", chunkSeen)
            } else {
                record("session-prompt-roundtrip", false)
                record("prompt-streamed-chunk", false)
            }
            server.onDisconnect()
            record("disconnect-clean", true)

            // Bina factory ke session banana saaf fail hota hai (crash nahi).
            val noFactoryManager = AcpSessionManager(sessionDao = null, agentFactory = null)
            val failedCleanly = try {
                noFactoryManager.createSession(".")
                false
            } catch (e: IllegalStateException) {
                e.message?.contains("No LLM provider") == true
            }
            record("no-factory-fails-clean", failedCleanly)
        } catch (e: Exception) {
            record("exception: $e", false)
        }
        val passed = results.count { it.second }
        return "Hermes ACP check: $passed/${results.size} PASS\n" +
            results.joinToString("\n") { (name, ok) -> "  ${if (ok) "PASS" else "FAIL"} $name" }
    }

    /** Check/fixture ke liye fake agent — koi network nahi, canned jawab. */
    class FakeAgentHandle(
        override val sessionId: String,
        override val model: String,
        override val provider: String? = "test-provider",
        override val baseUrl: String = "",
        override val apiMode: String? = null,
        override val supportsRedirect: Boolean = true,
    ) : AcpSessionManager.AcpAgentHandle {
        var cancelled = false

        override suspend fun runTurnStreaming(
            userContent: Any,
            history: List<AcpEvents.AcpHistoryMessage>,
            onTextDelta: (String) -> Unit,
            onToolCalls: (List<AcpSessionManager.TurnToolCall>) -> Unit,
        ): AcpSessionManager.TurnOutcome {
            val text = when (userContent) {
                is String -> userContent
                else -> "hello"
            }
            onTextDelta("Fake reply to: $text")
            val userMessage = AcpEvents.AcpHistoryMessage(role = "user", content = text)
            val assistantMessage = AcpEvents.AcpHistoryMessage(role = "assistant", content = "Fake reply to: $text")
            return AcpSessionManager.TurnOutcome(
                finalResponse = "Fake reply to: $text",
                messages = history + userMessage + assistantMessage,
                inputTokens = 10,
                outputTokens = 5,
                totalTokens = 15,
            )
        }

        override fun cancel() {
            cancelled = true
        }

        override fun redirect(text: String): Boolean = true

        override suspend fun resetSessionState() {}

        override suspend fun listTools(): List<Pair<String, String>> =
            listOf("read_file" to "Read a file", "terminal" to "Run a command")

        override fun contextLength(): Int = 200000

        override fun compressionThreshold(): Int = 160000

        override fun compressionEnabled(): Boolean = false
    }

    /** Version string — asal --version. */
    fun version(version: String = "0.1.0"): String = version
}
