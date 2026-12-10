package com.hermes.agent.agent.transports

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Codex app-server ke liye transport seam — Android roop ki neev.
 *
 * Asal Hermes (agent/transports/codex_app_server.py) `codex app-server` desktop
 * binary ko subprocess bana kar uske stdio par newline-delimited JSON-RPC 2.0
 * bolta hai. Android par woh binary hai hi nahi, isliye yahi protocol kisi
 * host (PC/VPS) par chal rahe app-server tak network se jata hai:
 *
 * - TCP socket: har message ek NDJSON line (stdio wala hi taar-roop; host par
 *   app-server ko kisi TCP bridge ke peeche rakha gaya ho).
 * - WebSocket: har text frame ek JSON-RPC message (codex app-server ka apna
 *   `--listen ws://...` roop).
 *
 * Endpoint configure na ho toh UnavailableCodexTransport — har koshish par
 * saaf transport error, kabhi nakli connection nahi.
 */
sealed interface CodexAppServerEndpoint {

    /** Is endpoint ke liye naya (abhi band) transport banao. */
    fun createTransport(): CodexTransport

    /** Saada TCP socket — NDJSON lines. */
    data class Tcp(val host: String, val port: Int) : CodexAppServerEndpoint {
        override fun createTransport(): CodexTransport = TcpCodexTransport(host, port)
    }

    /** WebSocket — har text frame ek JSON-RPC message. */
    data class WebSocket(val url: String) : CodexAppServerEndpoint {
        override fun createTransport(): CodexTransport = WebSocketCodexTransport(url)
    }

    /** Koi endpoint set nahi — saari koshishen saaf error dengi. */
    data class Unconfigured(val reason: String = DEFAULT_UNCONFIGURED_REASON) : CodexAppServerEndpoint {
        override fun createTransport(): CodexTransport = UnavailableCodexTransport(reason)
    }

    companion object {
        const val DEFAULT_UNCONFIGURED_REASON: String =
            "codex app-server endpoint is not configured: no host is set for the Codex app-server. " +
                "Start `codex app-server --listen ws://<host>:<port>` (or a TCP bridge to its stdio) on a " +
                "machine that has the codex CLI, then point the codex_app_server endpoint setting at it."

        /**
         * Settings wali kacchi string ko endpoint me badlo:
         * "ws://" ya "wss://" se WebSocket, "tcp://" ya saada "host:port" se TCP,
         * khaali/null se Unconfigured.
         */
        fun parse(raw: String?): CodexAppServerEndpoint {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return Unconfigured()
            val lower = value.lowercase()
            if (lower.startsWith("ws://") || lower.startsWith("wss://")) return WebSocket(value)
            val tcpPart = if (lower.startsWith("tcp://")) value.substring("tcp://".length) else value
            val idx = tcpPart.lastIndexOf(':')
            if (idx > 0) {
                val host = tcpPart.substring(0, idx).trim()
                val port = tcpPart.substring(idx + 1).trim().toIntOrNull()
                if (host.isNotEmpty() && port != null) return Tcp(host, port)
            }
            return Unconfigured("codex app-server endpoint '$value' samajh nahi aaya: ws://, wss://, tcp://host:port ya host:port chahiye.")
        }
    }
}

/**
 * Ek message-taar: connect, ek-pura-message bhejna, aur aane wale messages ki
 * khabar listener ko. Implementations apni thread/callback par onMessage
 * bula sakti hain; client andar se thread-safe hai.
 */
interface CodexTransport {

    /** Connection zinda hai ya nahi (asal client ke is_alive ka Android roop). */
    val isOpen: Boolean

    /** Client apna listener lagata hai; connect se pehle set hona chahiye. */
    var listener: Listener?

    /** Connection kholo; fail ho toh CodexAppServerTransportException. */
    suspend fun connect()

    /** Ek pura JSON message bhejo (NDJSON line ya WS frame — andar ki baat). Fail par transport exception. */
    suspend fun send(text: String)

    /** Connection band karo; dobara bulana surakshit hai. */
    fun close()

    interface Listener {
        /** Ek pura aaya hua JSON message (bina newline ke). */
        fun onMessage(text: String)

        /** Connection band ho gaya (EOF, fail, ya close ke baad). */
        fun onClosed(reason: String?)
    }
}

/** Koi endpoint nahi — har koshish par wahi saaf wajah. Kabhi nakli safalta nahi. */
class UnavailableCodexTransport(private val reason: String) : CodexTransport {
    override val isOpen: Boolean get() = false
    override var listener: CodexTransport.Listener? = null

    override suspend fun connect() {
        throw CodexAppServerTransportException(reason)
    }

    override suspend fun send(text: String) {
        throw CodexAppServerTransportException(reason)
    }

    override fun close() = Unit
}

/** TCP socket transport — stdio wala hi NDJSON taar-roop, sirf taar badla hai. */
class TcpCodexTransport(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Int = 10_000,
) : CodexTransport {

    @Volatile private var socket: Socket? = null
    @Volatile private var writer: BufferedWriter? = null
    private val sendLock = Any()
    private val closedNotified = AtomicBoolean(false)

    override val isOpen: Boolean get() = socket?.isConnected == true && socket?.isClosed == false
    override var listener: CodexTransport.Listener? = null

    override suspend fun connect() {
        withContext(Dispatchers.IO) {
            val sock = Socket()
            try {
                sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
            } catch (e: Exception) {
                try { sock.close() } catch (_: Exception) { }
                throw CodexAppServerTransportException(
                    "codex app-server connection to $host:$port failed: ${e.message}",
                )
            }
            socket = sock
            writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val t = Thread({
                var failure: String? = null
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isNotBlank()) listener?.onMessage(line)
                    }
                } catch (e: Exception) {
                    failure = e.message
                } finally {
                    if (closedNotified.compareAndSet(false, true)) {
                        listener?.onClosed(failure)
                    }
                }
            }, "codex-app-server-tcp-reader")
            t.isDaemon = true
            t.start()
        }
    }

    override suspend fun send(text: String) {
        withContext(Dispatchers.IO) {
            val w = writer
            if (!isOpen || w == null) {
                throw CodexAppServerTransportException("codex app-server connection is not open")
            }
            try {
                synchronized(sendLock) {
                    w.write(text)
                    w.write("\n")
                    w.flush()
                }
            } catch (e: Exception) {
                throw CodexAppServerTransportException(
                    "codex app-server connection closed unexpectedly: ${e.message}",
                )
            }
        }
    }

    override fun close() {
        try { socket?.close() } catch (_: Exception) { }
        socket = null
        writer = null
    }
}

/** WebSocket transport — codex app-server ke `--listen ws://...` roop ke liye (OkHttp). */
class WebSocketCodexTransport(
    private val url: String,
    private val httpClient: OkHttpClient = OkHttpClient(),
) : CodexTransport {

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var open: Boolean = false
    private val closedNotified = AtomicBoolean(false)

    override val isOpen: Boolean get() = open
    override var listener: CodexTransport.Listener? = null

    override suspend fun connect() {
        suspendCancellableCoroutine { cont ->
            val request = Request.Builder().url(url).build()
            val wsListener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    open = true
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    listener?.onMessage(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    open = false
                    if (closedNotified.compareAndSet(false, true)) {
                        listener?.onClosed(reason.ifBlank { null })
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    open = false
                    if (cont.isActive) {
                        cont.resumeWithException(
                            CodexAppServerTransportException(
                                "codex app-server websocket to $url failed: ${t.message}",
                            ),
                        )
                    } else if (closedNotified.compareAndSet(false, true)) {
                        listener?.onClosed(t.message)
                    }
                }
            }
            val ws = httpClient.newWebSocket(request, wsListener)
            webSocket = ws
            cont.invokeOnCancellation { ws.cancel() }
        }
    }

    override suspend fun send(text: String) {
        val ws = webSocket
        if (!open || ws == null) {
            throw CodexAppServerTransportException("codex app-server connection is not open")
        }
        if (!ws.send(text)) {
            throw CodexAppServerTransportException("codex app-server websocket send queue is full or closed")
        }
    }

    override fun close() {
        open = false
        try { webSocket?.close(1000, null) } catch (_: Exception) { }
        webSocket = null
    }
}
