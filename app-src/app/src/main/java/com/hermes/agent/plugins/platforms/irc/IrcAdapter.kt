package com.hermes.agent.plugins.platforms.irc

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraInt
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.stripMarkdownBasic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocketFactory

// IRC adapter — asal `plugins/platforms/irc/adapter.py`
// (`IRCAdapter`, 614 lines) ka Android roop.
//
// Transport: Python stdlib `asyncio` only — Android par bhi koi
// dependency nahi: raw socket (`Socket`/`SSLSocket`) + CRLF lines,
// UTF-8 (`errors="replace"`). Polling nahi — persistent socket,
// foreground service ke andar chalta hai.
//
// Android form: socket receive loop + PRIVMSG send. Passwords sirf
// config se; TLS hi ekmatra suraksha hai (nick koi bhi claim kar
// sakta hai — asal setup warning bhi yahi kehta hai).

/** Max message length — asal default `max_message_length = 450`. */
const val IRC_DEFAULT_MAX_MESSAGE_LENGTH = 450

/** IRC line limit — asal 510 bytes (CRLF samet). */
const val IRC_LINE_LIMIT_BYTES = 510

/** Send flood sleep — asal 0.3 s per line. */
const val IRC_SEND_LINE_DELAY_MS = 300L

/** Connect/registration timeout — asal 30 s. */
const val IRC_CONNECT_TIMEOUT_MS = 30_000

/** Adapter config — asal `extra` + env (env jeetta hai). */
data class IrcAdapterConfig(
    val server: String,
    val channel: String,
    val nickname: String = "hermes-bot",
    val port: Int? = null,
    val useTls: Boolean = true,
    val serverPassword: String? = null,
    val nickservPassword: String? = null,
    val allowedUsers: Set<String> = emptySet(),
    val maxMessageLength: Int = IRC_DEFAULT_MAX_MESSAGE_LENGTH,
    val extra: Map<String, Any?> = emptyMap()
) {
    val effectivePort: Int get() = port ?: if (useTls) 6697 else 6667

    companion object {
        fun fromExtra(server: String, channel: String, extra: Map<String, Any?>): IrcAdapterConfig {
            val useTls = extraBool(extra, "use_tls", true)
            return IrcAdapterConfig(
                server = server,
                channel = channel,
                nickname = extraString(extra, "nickname") ?: "hermes-bot",
                port = (extra["port"] as? Number)?.toInt()
                    ?: extra["port"]?.toString()?.toIntOrNull(),
                useTls = useTls,
                serverPassword = extraString(extra, "server_password"),
                nickservPassword = extraString(extra, "nickserv_password"),
                allowedUsers = (extra["allowed_users"] as? Collection<*>)
                    ?.mapNotNull { it?.toString()?.lowercase() }?.toSet() ?: emptySet(),
                maxMessageLength = extraInt(extra, "max_message_length", IRC_DEFAULT_MAX_MESSAGE_LENGTH),
                extra = extra
            )
        }
    }
}

/** Inbound IRC message — asal `_dispatch_message` ka `MessageEvent`. */
data class IrcInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val timestampMillis: Long
)

/** Parsed IRC line — asal `_parse_irc_message`. */
data class IrcParsedLine(val prefix: String?, val command: String, val params: List<String>)

fun parseIrcMessage(raw: String): IrcParsedLine? {
    var rest = raw
    var prefix: String? = null
    if (rest.startsWith(":")) {
        val space = rest.indexOf(' ')
        if (space < 0) return null
        prefix = rest.substring(1, space)
        rest = rest.substring(space + 1).trimStart()
    }
    val parts = rest.split(" ")
    if (parts.isEmpty()) return null
    val command = parts[0]
    val params = mutableListOf<String>()
    var i = 1
    while (i < parts.size) {
        val p = parts[i]
        if (p.startsWith(":")) {
            params.add(parts.subList(i, parts.size).joinToString(" ").removePrefix(":"))
            break
        }
        params.add(p)
        i++
    }
    return IrcParsedLine(prefix, command, params)
}

/** Prefix se nick — asal `_extract_nick`. */
fun extractIrcNick(prefix: String?): String = prefix?.substringBefore('!') ?: ""

/** Channel check — asal `_is_irc_channel` (`#&+!`). */
fun isIrcChannel(target: String): Boolean =
    target.isNotEmpty() && target[0] in "#&+!"

/** Control chars hatana — asal `_strip_irc_control_chars`. */
fun stripIrcControlChars(text: String): String =
    text.replace("\r", " ").replace("\n", " ").replace("\u0000", "")

/** PRIVMSG budget — asal `_privmsg_budget`: 510 − len("PRIVMSG <target> :") − 2. */
fun privmsgBudget(target: String): Int =
    IRC_LINE_LIMIT_BYTES - "PRIVMSG $target :".toByteArray(Charsets.UTF_8).size - 2

/** Ek paragraph ko UTF-8 chunks me kaatna — asal `_chunk_paragraph`. */
fun chunkIrcParagraph(paragraph: String, maxBytes: Int): List<String> {
    val out = mutableListOf<String>()
    var rest = paragraph
    while (rest.toByteArray(Charsets.UTF_8).size > maxBytes) {
        // Binary search: sabse bada fitting char prefix.
        var lo = 1
        var hi = rest.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (rest.substring(0, mid).toByteArray(Charsets.UTF_8).size <= maxBytes) lo = mid else hi = mid - 1
        }
        var cut = lo
        val spaceIdx = rest.substring(0, cut).lastIndexOf(' ')
        if (spaceIdx > maxBytes / 3) cut = spaceIdx
        out.add(rest.substring(0, cut))
        rest = rest.substring(cut).trimStart()
    }
    if (rest.isNotEmpty()) out.add(rest)
    return out
}

class IrcAdapter(
    private val config: IrcAdapterConfig,
    private val onMessage: suspend (IrcInboundEvent) -> String?
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var receiveJob: Job? = null
    private var socket: Socket? = null
    private var out: OutputStream? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private var currentNick: String = config.nickname
    private var registered = false

    /** Asal `connect()` — PASS/NICK/USER, 001 ka intezaar, NickServ, JOIN. */
    suspend fun connect(): Boolean {
        state = PlatformConnectionState.CONNECTING
        return withContext(Dispatchers.IO) {
            try {
                val plain = Socket()
                plain.soTimeout = IRC_CONNECT_TIMEOUT_MS
                plain.connect(InetSocketAddress(config.server, config.effectivePort), IRC_CONNECT_TIMEOUT_MS)
                val sock: Socket = if (config.useTls) {
                    (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(plain, config.server, config.effectivePort, true) as Socket
                } else {
                    plain
                }
                socket = sock
                out = sock.getOutputStream()
                config.serverPassword?.let { sendRaw("PASS $it") }
                sendRaw("NICK ${config.nickname}")
                sendRaw("USER ${config.nickname} 0 * :Hermes Agent")
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                // 001 RPL_WELCOME ka intezaar (30 s).
                val deadline = System.currentTimeMillis() + IRC_CONNECT_TIMEOUT_MS
                var welcomed = false
                val buffered = ArrayDeque<String>()
                while (System.currentTimeMillis() < deadline && !welcomed) {
                    val line = reader.readLine() ?: break
                    val parsed = parseIrcMessage(line) ?: continue
                    when (parsed.command) {
                        "001" -> {
                            welcomed = true
                            currentNick = parsed.params.getOrNull(0) ?: config.nickname
                        }
                        "433" -> {
                            // Nick in use — asal retry: nick_ / nick_1, nick_2...
                            currentNick = nextNick(currentNick)
                            sendRaw("NICK $currentNick")
                        }
                        "PING" -> sendRaw("PONG :${parsed.params.getOrNull(0).orEmpty()}")
                        else -> buffered.addLast(line)
                    }
                }
                if (!welcomed) {
                    state = PlatformConnectionState.FATAL
                    fatalError = "irc_registration_timeout"
                    return@withContext false
                }
                config.nickservPassword?.let {
                    sendRaw("PRIVMSG NickServ :IDENTIFY $it")
                    Thread.sleep(2000)
                }
                for (channel in config.channel.split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
                    sendRaw("JOIN $channel")
                }
                registered = true
                state = PlatformConnectionState.CONNECTED
                receiveJob = scope.launch { receiveLoop(reader, buffered) }
                true
            } catch (e: Exception) {
                Log.w("IrcAdapter", "IRC connect fail: ${e.message}")
                state = PlatformConnectionState.DISCONNECTED
                false
            }
        }
    }

    private fun nextNick(nick: String): String {
        val m = Regex("_(\\d+)$").find(nick)
        return if (m != null) {
            nick.substring(0, m.range.first) + "_${m.groupValues[1].toInt() + 1}"
        } else {
            "${nick}_1"
        }
    }

    fun disconnect() {
        receiveJob?.cancel()
        receiveJob = null
        runCatching {
            sendRaw("QUIT :Hermes Agent")
            Thread.sleep(500)
        }
        runCatching { socket?.close() }
        socket = null
        registered = false
        state = PlatformConnectionState.DISCONNECTED
    }

    private fun sendRaw(line: String) {
        val clean = stripIrcControlChars(line)
        out?.write("$clean\r\n".toByteArray(Charsets.UTF_8))
        out?.flush()
    }

    /** Asal `_receive_loop` — 4096-byte chunks, CRLF split. */
    private suspend fun receiveLoop(reader: BufferedReader, buffered: ArrayDeque<String>) {
        for (line in buffered) handleLine(line)
        try {
            while (scope.isActive) {
                val line = withContext(Dispatchers.IO) { reader.readLine() } ?: break
                handleLine(line)
            }
        } catch (e: Exception) {
            Log.w("IrcAdapter", "IRC receive fail: ${e.message}")
        }
        state = PlatformConnectionState.FATAL
        fatalError = "irc_connection_lost"
    }

    /** Asal `_handle_line` — PING/001/433/PRIVMSG/NICK. */
    private suspend fun handleLine(raw: String) {
        val parsed = parseIrcMessage(raw) ?: return
        when (parsed.command) {
            "PING" -> sendRaw("PONG :${parsed.params.getOrNull(0).orEmpty()}")
            "001" -> {
                registered = true
                currentNick = parsed.params.getOrNull(0) ?: currentNick
            }
            "433" -> {
                currentNick = nextNick(currentNick)
                sendRaw("NICK $currentNick")
            }
            "NICK" -> {
                if (extractIrcNick(parsed.prefix).equals(currentNick, ignoreCase = true)) {
                    currentNick = parsed.params.getOrNull(0) ?: currentNick
                }
            }
            "PRIVMSG" -> {
                if (parsed.params.size >= 2) {
                    handlePrivmsg(parsed.prefix, parsed.params[0], parsed.params[1])
                }
            }
        }
    }

    /** Asal `_handle_privmsg` — CTCP, channel address gate, allowlist. */
    private suspend fun handlePrivmsg(prefix: String?, target: String, text: String) {
        val nick = extractIrcNick(prefix)
        if (nick.equals(currentNick, ignoreCase = true)) return
        var body = text
        // CTCP ACTION → "* nick text"; baaki CTCP drop.
        if (body.startsWith("\u0001ACTION ") && body.endsWith("\u0001")) {
            body = "* $nick ${body.removePrefix("\u0001ACTION ").removeSuffix("\u0001")}"
        } else if (body.startsWith("\u0001")) {
            return
        }
        val isChannel = isIrcChannel(target)
        if (isChannel) {
            // Sirf tab jab nick se addressed ho: `nick:`, `nick,`, `nick `.
            val lower = body.lowercase()
            val nickLower = currentNick.lowercase()
            val addressed = when {
                lower.startsWith("$nickLower:") -> body.substring(nickLower.length + 1).trim()
                lower.startsWith("$nickLower,") -> body.substring(nickLower.length + 1).trim()
                lower.startsWith("$nickLower ") -> body.substring(nickLower.length + 1).trim()
                else -> null
            } ?: return
            body = addressed
        }
        if (config.allowedUsers.isNotEmpty() && nick.lowercase() !in config.allowedUsers) return
        val event = IrcInboundEvent(
            text = body,
            chatId = if (isChannel) target else nick,
            chatType = if (isChannel) "group" else "dm",
            userId = nick,
            userName = nick,
            messageId = System.currentTimeMillis().toString(),
            timestampMillis = System.currentTimeMillis()
        )
        val reply = onMessage(event)
        if (!reply.isNullOrEmpty()) send(event.chatId, reply)
    }

    /** Asal `send()` — markdown strip, paragraph split, byte-aware chunks, 0.3 s gap. */
    suspend fun send(chatId: String, content: String): Boolean {
        if (!registered) return false
        val clean = stripMarkdownBasic(content)
        val maxBytes = minOf(config.maxMessageLength, privmsgBudget(chatId))
        val lines = mutableListOf<String>()
        for (paragraph in clean.split("\n")) {
            if (paragraph.isBlank()) continue
            lines.addAll(chunkIrcParagraph(paragraph, maxBytes))
        }
        if (lines.isEmpty()) lines.add("")
        return withContext(Dispatchers.IO) {
            try {
                for (line in lines) {
                    sendRaw("PRIVMSG $chatId :${stripIrcControlChars(line)}")
                    delay(IRC_SEND_LINE_DELAY_MS)
                }
                true
            } catch (e: Exception) {
                Log.w("IrcAdapter", "IRC send fail: ${e.message}")
                false
            }
        }
    }

    fun getChatInfo(chatId: String): Map<String, String> {
        val type = if (isIrcChannel(chatId)) "group" else "dm"
        return mapOf("name" to chatId, "type" to type)
    }
}
