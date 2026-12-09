package com.hermes.agent.plugins.platforms.email

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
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
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import java.util.UUID
import javax.net.ssl.SSLSocketFactory

// Email adapter — asal `plugins/platforms/email/adapter.py`
// (`EmailAdapter`, 1008 lines) ka Android roop.
//
// Transport: Python stdlib `imaplib`/`smtplib` — Android par koi
// JavaMail dependency nahi hai, isliye IMAP/SMTP yaha raw socket par
// likha gaya hai (Socket/SSLSocket + tag wale IMAP commands + SMTP
// EHLO/STARTTLS/AUTH LOGIN/DATA). Polling loop foreground service
// ke andar chalta hai.
//
// Security: `From:` ko attacker-controlled mana jata hai — asal
// `_verify_sender_authentication` jaisa hi guard yaha hai:
// `Authentication-Results` ka pehla header + configured authserv-id
// + DMARC/SPF/DKIM pass + alignment; warna fail-closed. Token/config
// sirf user-saved jagah se.

/** Max message length — asal `MAX_MESSAGE_LENGTH = 50_000`. */
const val EMAIL_MAX_MESSAGE_LENGTH = 50_000

/** Poll interval — asal `EMAIL_POLL_INTERVAL = 15` s. */
const val EMAIL_DEFAULT_POLL_INTERVAL_SECONDS = 15L

/** Seen UID cap — asal `_seen_uids_max = 2000`. */
const val EMAIL_SEEN_UIDS_MAX = 2000

/** Pre-auth header fetch cap — asal 64 KiB + 1 byte (fail-closed). */
const val EMAIL_PREAUTH_HEADER_BYTES = 65_537

/** IMAP/SMTP timeout — asal 30 s. */
const val EMAIL_SOCKET_TIMEOUT_MS = 30_000

/** Security mode — asal `_normalize_security` aliases. */
enum class EmailSecurity { TLS, STARTTLS, PLAIN }

fun normalizeEmailSecurity(raw: String?, default: EmailSecurity): EmailSecurity {
    return when (raw?.trim()?.lowercase()) {
        "tls", "ssl", "implicit" -> EmailSecurity.TLS
        "starttls" -> EmailSecurity.STARTTLS
        "plain", "none" -> EmailSecurity.PLAIN
        else -> default
    }
}

/** Adapter config — asal `extra` + env wale keys. */
data class EmailAdapterConfig(
    val address: String,
    val password: String,
    val imapHost: String,
    val imapPort: Int = 993,
    val imapSecurity: EmailSecurity = EmailSecurity.TLS,
    val imapTlsVerify: Boolean = true,
    val smtpHost: String,
    val smtpPort: Int = 587,
    val smtpSecurity: EmailSecurity = EmailSecurity.STARTTLS,
    val smtpTlsVerify: Boolean = true,
    val pollIntervalSeconds: Long = EMAIL_DEFAULT_POLL_INTERVAL_SECONDS,
    val allowedUsers: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false,
    /** Receiving MTA ka authserv-id — sender auth ke liye zaroori. */
    val authservId: String? = null,
    val requireAuthenticatedSender: Boolean = true,
    val trustFromHeader: Boolean = false,
    val skipAttachments: Boolean = false,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(address: String, password: String, extra: Map<String, Any?>): EmailAdapterConfig {
            val smtpPort = (extra["smtp_port"] as? Number)?.toInt()
                ?: extra["smtp_port"]?.toString()?.toIntOrNull() ?: 587
            return EmailAdapterConfig(
                address = address,
                password = password,
                imapHost = extraString(extra, "imap_host").orEmpty(),
                imapPort = (extra["imap_port"] as? Number)?.toInt()
                    ?: extra["imap_port"]?.toString()?.toIntOrNull() ?: 993,
                imapSecurity = normalizeEmailSecurity(extraString(extra, "imap_security"), EmailSecurity.TLS),
                imapTlsVerify = extraBool(extra, "imap_tls_verify", true),
                smtpHost = extraString(extra, "smtp_host").orEmpty(),
                smtpPort = smtpPort,
                smtpSecurity = normalizeEmailSecurity(
                    extraString(extra, "smtp_security"),
                    if (smtpPort == 465) EmailSecurity.TLS else EmailSecurity.STARTTLS
                ),
                smtpTlsVerify = extraBool(extra, "smtp_tls_verify", true),
                allowedUsers = (extra["allowed_users"] as? Collection<*>)
                    ?.mapNotNull { it?.toString()?.lowercase() }?.toSet() ?: emptySet(),
                authservId = extraString(extra, "authserv_id"),
                requireAuthenticatedSender = extraBool(extra, "require_authenticated_sender", true),
                trustFromHeader = extraBool(extra, "trust_from_header", false),
                skipAttachments = extraBool(extra, "skip_attachments", false),
                extra = extra
            )
        }
    }
}

/** Inbound email — asal `_dispatch_message` ka `MessageEvent`. */
data class EmailInboundEvent(
    val text: String,
    val chatId: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val subject: String,
    val inReplyTo: String?,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList()
)

/** Parsed email headers — asal `_message_metadata`. */
data class EmailHeaders(
    val from: String,
    val fromName: String,
    val subject: String,
    val messageId: String?,
    val inReplyTo: String?,
    val date: String?,
    val authResults: List<String>
)

/** From header se address nikalna — asal `_extract_email_address`. */
fun extractEmailAddress(fromHeader: String): String {
    val raw = fromHeader.trim().take(2048)
    val lt = raw.lastIndexOf('<')
    val gt = raw.lastIndexOf('>')
    if (lt >= 0 && gt > lt) {
        val addr = raw.substring(lt + 1, gt).trim().lowercase()
        if ('@' in addr) return addr
    }
    // Unquoted `Name addr@domain` fallback — sirf saaf case me.
    val parts = raw.split("\\s+".toRegex())
    for (p in parts) {
        val a = p.trim('<', '>', ',', ';').lowercase()
        if ('@' in a && '"' !in raw && ';' !in raw && ':' !in raw && '(' !in raw) return a
    }
    return raw.lowercase()
}

/** Automated sender — asal `_is_automated_sender`. */
fun isAutomatedSender(from: String, headers: Map<String, String>): Boolean {
    val lower = from.lowercase()
    if (listOf(
            "noreply", "no-reply", "no_reply", "donotreply", "do-not-reply",
            "mailer-daemon", "postmaster", "bounce", "notifications@",
            "automated@", "auto-confirm", "auto-reply", "automailer"
        ).any { it in lower }) return true
    val autoSubmitted = headers.entries.firstOrNull {
        it.key.equals("Auto-Submitted", ignoreCase = true)
    }?.value?.trim()?.lowercase()
    if (autoSubmitted != null && autoSubmitted != "no") return true
    val precedence = headers.entries.firstOrNull {
        it.key.equals("Precedence", ignoreCase = true)
    }?.value?.trim()?.lowercase()
    if (precedence in setOf("bulk", "list", "junk")) return true
    if (headers.keys.any { it.equals("X-Auto-Response-Suppress", ignoreCase = true) }) return true
    if (headers.keys.any { it.equals("List-Unsubscribe", ignoreCase = true) }) return true
    return false
}

/**
 * Sender authentication — asal `_verify_sender_authentication`.
 * Sirf PEHLA `Authentication-Results` header bharosemand hai; uska
 * clause 0 configured authserv-id se milna chahiye, warna fail-closed.
 * Pass: ek DMARC pass (aligned header.from) ya ek SPF pass (aligned
 * mailfrom) ya koi DKIM pass (aligned header.d). Ek se zyada DMARC/SPF
 * clause ho toh fail.
 */
fun verifySenderAuthentication(headers: EmailHeaders, authservId: String?): Pair<Boolean, String> {
    if (authservId.isNullOrBlank()) {
        return false to "authserv-id is not configured; refusing to trust Authentication-Results"
    }
    val ar = headers.authResults.firstOrNull()
        ?: return false to "no Authentication-Results header"
    val clauses = splitAuthClauses(ar)
    if (clauses.isEmpty()) return false to "no Authentication-Results from trusted authserv-id"
    if (clauses[0].trim().lowercase() != authservId.lowercase()) {
        return false to "no Authentication-Results from trusted authserv-id"
    }
    val fromDomain = headers.from.substringAfter('@', "").lowercase()
    fun aligned(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        val d = domain.lowercase().trim()
        return d == fromDomain || fromDomain.endsWith(".$d")
    }
    var dmarcPass = 0
    var spfPass = 0
    var dkimPass = false
    for (clause in clauses.drop(1)) {
        val props = parseAuthProps(clause)
        val method = props["method"]?.lowercase()
        val result = props["result"]?.lowercase()
        when (method) {
            "dmarc" -> if (result == "pass" && aligned(props["header.from"])) dmarcPass++
            "spf" -> if (result == "pass" && aligned(props["smtp.mailfrom"] ?: props["smtp.from"] ?: props["envelope-from"])) spfPass++
            "dkim" -> if (result == "pass" && aligned(props["header.d"] ?: props["header.from"])) dkimPass = true
        }
    }
    if (dmarcPass == 1) return true to "dmarc"
    if (dmarcPass > 1) return false to "multiple DMARC results"
    if (spfPass == 1) return true to "spf"
    if (spfPass > 1) return false to "multiple SPF results"
    if (dkimPass) return true to "dkim"
    return false to "no passing authentication"
}

/** `;` par clause todna — quotes/comments ke andar wala `;` nahi. */
fun splitAuthClauses(header: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var inQuote = false
    var depth = 0
    for (ch in header) {
        when {
            ch == '"' -> { inQuote = !inQuote; cur.append(ch) }
            ch == '(' && !inQuote -> { depth++; cur.append(ch) }
            ch == ')' && !inQuote -> { depth--; cur.append(ch) }
            ch == ';' && !inQuote && depth == 0 -> { out.add(cur.toString()); cur.clear() }
            else -> cur.append(ch)
        }
    }
    if (cur.isNotEmpty()) out.add(cur.toString())
    return out.map { it.trim() }.filter { it.isNotEmpty() }
}

/** Clause ke `key=value` props — asal `_auth_props`. */
fun parseAuthProps(clause: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    val parts = clause.trim().split(Regex("\\s+"))
    if (parts.isNotEmpty()) {
        val first = parts[0].split("=", limit = 2)
        if (first.size == 2) {
            out["method"] = first[0].trim()
            out["result"] = first[1].trim()
        }
    }
    for (p in parts.drop(1)) {
        val kv = p.split("=", limit = 2)
        if (kv.size == 2) out[kv[0].trim().lowercase()] = kv[1].trim().trim('"')
    }
    return out
}

/** HTML body ko plain text me badalna — asal `_strip_html`. */
fun stripHtmlEmail(html: String): String {
    var out = html
    out = out.replace(Regex("(?i)<br\\s*/?>"), "\n")
    out = out.replace(Regex("(?i)</p>"), "\n")
    out = out.replace(Regex("<[^>]+>"), "")
    out = out.replace("&nbsp;", " ").replace("&amp;", "&")
        .replace("&lt;", "<").replace("&gt;", ">")
    out = out.replace(Regex("\n{3,}"), "\n\n")
    return out.trim()
}

class EmailAdapter(
    private val config: EmailAdapterConfig,
    private val onMessage: suspend (EmailInboundEvent) -> String?,
    private val mediaCacheDir: java.io.File? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val seenUids = LinkedHashSet<Long>()
    private val threadContext = HashMap<String, Pair<String, String>>()
    private var baselineDone = false

    /** Asal `connect()` — config jaanch, IMAP+SMTP probe, poll loop. */
    suspend fun connect(): Boolean {
        if (config.address.isBlank() || config.password.isBlank() ||
            config.imapHost.isBlank() || config.smtpHost.isBlank()
        ) {
            state = PlatformConnectionState.FATAL
            fatalError = "email_missing_configuration"
            return false
        }
        state = PlatformConnectionState.CONNECTING
        val imapOk = withContext(Dispatchers.IO) { probeImap() }
        if (!imapOk) {
            state = PlatformConnectionState.FATAL
            fatalError = "email_imap_fetch_failed"
            return false
        }
        val smtpOk = withContext(Dispatchers.IO) { probeSmtp() }
        if (!smtpOk) {
            state = PlatformConnectionState.FATAL
            fatalError = "email_auth_error"
            return false
        }
        state = PlatformConnectionState.CONNECTED
        pollJob = scope.launch { pollLoop() }
        return true
    }

    fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        scope.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            withContext(Dispatchers.IO) { runCatching { checkInbox() } }
            delay(config.pollIntervalSeconds * 1000)
        }
    }

    /** Asal `_check_inbox` — UNSEEN UIDs, pehle pre-auth header, phir RFC822. */
    private fun checkInbox() {
        val client = ImapClient(config) ?: return
        try {
            client.login()
            client.selectInbox()
            val unseen = client.uidSearchUnseen()
            for (uid in unseen) {
                if (uid in seenUids) continue
                val headerText = client.fetchHeader(uid) ?: continue
                val headers = parseHeaders(headerText)
                val sender = extractEmailAddress(headers.from)
                if (!senderAccepted(sender, headers)) {
                    markConsumed(client, uid)
                    continue
                }
                val raw = client.fetchFull(uid) ?: continue
                markConsumed(client, uid)
                dispatchMessage(raw, headers, sender)
            }
            if (!baselineDone) {
                // Pehli connect par saare maujooda mail seen mana jata hai.
                for (uid in unseen) seenUids.add(uid)
                baselineDone = true
            }
        } catch (e: Exception) {
            Log.w("EmailAdapter", "inbox check fail: ${e.message}")
        } finally {
            client.close()
        }
    }

    private fun markConsumed(client: ImapClient, uid: Long) {
        seenUids.add(uid)
        while (seenUids.size > EMAIL_SEEN_UIDS_MAX) seenUids.remove(seenUids.first())
        runCatching { client.markSeen(uid) }
    }

    /** Asal `_sender_accepted` — self/automated/allowlist/sender-auth. */
    private fun senderAccepted(sender: String, headers: EmailHeaders): Boolean {
        if (sender.equals(config.address, ignoreCase = true)) return false
        val headerMap = mapOf(
            "Auto-Submitted" to (headers.authResults.firstOrNull() ?: ""),
        )
        if (isAutomatedSender(sender, headerMap)) return false
        if (config.allowedUsers.isNotEmpty() && sender.lowercase() !in config.allowedUsers) {
            return false
        }
        if (config.requireAuthenticatedSender && !config.trustFromHeader) {
            val (ok, reason) = verifySenderAuthentication(headers, config.authservId)
            if (!ok) {
                Log.w("EmailAdapter", "sender auth fail ($sender): $reason")
                return false
            }
        }
        return true
    }

    /** Asal `_dispatch_message` — subject, body, attachments. */
    private fun dispatchMessage(raw: String, headers: EmailHeaders, sender: String) {
        val body = extractTextBody(raw)
        val subject = headers.subject
        val text = if (subject.startsWith("Re:", ignoreCase = true) || subject.isEmpty()) {
            body.ifEmpty { "(empty email)" }
        } else {
            "[Subject: $subject]\n\n$body".ifEmpty { "(empty email)" }
        }
        val (mediaUrls, mediaTypes) = if (config.skipAttachments) {
            emptyList<String>() to emptyList<String>()
        } else {
            extractAttachments(raw)
        }
        val msgType = when {
            mediaTypes.any { it.startsWith("application/") || it.startsWith("text/") } -> "DOCUMENT"
            mediaTypes.any { it.startsWith("image/") } -> "PHOTO"
            else -> "TEXT"
        }
        threadContext[sender] = subject to (headers.messageId ?: "")
        val event = EmailInboundEvent(
            text = text.take(EMAIL_MAX_MESSAGE_LENGTH),
            chatId = sender,
            userId = sender,
            userName = headers.fromName.ifEmpty { sender },
            messageId = headers.messageId ?: UUID.randomUUID().toString(),
            subject = subject,
            inReplyTo = headers.inReplyTo,
            mediaUrls = mediaUrls,
            mediaTypes = mediaTypes
        )
        scope.launch {
            val reply = onMessage(event)
            if (!reply.isNullOrEmpty()) send(sender, reply, replyToMessageId = headers.messageId)
        }
    }

    /** Asal `send()` — reply headers + SMTP. */
    suspend fun send(to: String, content: String, replyToMessageId: String? = null): Boolean {
        return withContext(Dispatchers.IO) {
            val thread = threadContext[to]
            val subject = thread?.first?.takeIf { it.isNotEmpty() } ?: "Hermes Agent"
            val subjectLine = if (subject.startsWith("Re:", ignoreCase = true)) subject else "Re: $subject"
            val msgId = "<hermes-${UUID.randomUUID().toString().replace("-", "").take(12)}@${config.address.substringAfter('@', "localhost")}>"
            val sb = StringBuilder()
            sb.append("From: ${config.address}\r\n")
            sb.append("To: $to\r\n")
            sb.append("Subject: $subjectLine\r\n")
            sb.append("Message-ID: $msgId\r\n")
            val replyId = replyToMessageId ?: thread?.second?.takeIf { it.isNotEmpty() }
            if (!replyId.isNullOrBlank()) {
                sb.append("In-Reply-To: $replyId\r\n")
                sb.append("References: $replyId\r\n")
            }
            sb.append("Date: ${java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", java.util.Locale.US).format(java.util.Date())}\r\n")
            sb.append("Content-Type: text/plain; charset=utf-8\r\n")
            sb.append("\r\n")
            sb.append(content)
            SmtpClient(config).sendMail(config.address, to, sb.toString())
        }
    }

    private fun probeImap(): Boolean {
        val client = ImapClient(config) ?: return false
        return try {
            client.login()
            client.selectInbox()
            true
        } catch (e: Exception) {
            false
        } finally {
            client.close()
        }
    }

    private fun probeSmtp(): Boolean = SmtpClient(config).probe()

    fun getChatInfo(chatId: String): Map<String, String> {
        val subject = threadContext[chatId]?.first.orEmpty()
        return mapOf("name" to chatId, "type" to "dm", "subject" to subject)
    }
}

/** Header text se EmailHeaders — asal `_parse_fetched_headers`. */
fun parseHeaders(headerText: String): EmailHeaders {
    val map = LinkedHashMap<String, MutableList<String>>()
    var currentKey: String? = null
    for (line in headerText.lines()) {
        if (line.startsWith(" ") || line.startsWith("\t")) {
            currentKey?.let { map[it]?.let { list -> list[list.lastIndex] += " " + line.trim() } }
            continue
        }
        val idx = line.indexOf(':')
        if (idx > 0) {
            currentKey = line.substring(0, idx).trim()
            map.getOrPut(currentKey) { mutableListOf() }.add(line.substring(idx + 1).trim())
        }
    }
    fun one(key: String): String? = map.entries.firstOrNull {
        it.key.equals(key, ignoreCase = true)
    }?.value?.firstOrNull()
    val fromRaw = one("From").orEmpty()
    val fromName = fromRaw.substringBefore('<').trim().trim('"')
    return EmailHeaders(
        from = fromRaw,
        fromName = fromName,
        subject = one("Subject").orEmpty(),
        messageId = one("Message-ID"),
        inReplyTo = one("In-Reply-To"),
        date = one("Date"),
        authResults = map.entries.filter {
            it.key.equals("Authentication-Results", ignoreCase = true)
        }.flatMap { it.value }
    )
}

/** MIME text body — pehle text/plain, warna text/html strip. */
fun extractTextBody(raw: String): String {
    val boundary = Regex("boundary=\"?([^\";\\r\\n]+)\"?", RegexOption.IGNORE_CASE)
        .find(raw)?.groupValues?.getOrNull(1)
    if (boundary == null) {
        return raw.substringAfter("\r\n\r\n", "").ifEmpty { raw.substringAfter("\n\n", "") }.trim()
    }
    val parts = raw.split("--$boundary")
    var htmlFallback = ""
    for (part in parts) {
        val lower = part.lowercase()
        val body = part.substringAfter("\r\n\r\n", "").ifEmpty { part.substringAfter("\n\n", "") }
        val decoded = decodeMimeBody(body, part)
        when {
            "content-type: text/plain" in lower -> return decoded.trim()
            "content-type: text/html" in lower -> htmlFallback = stripHtmlEmail(decoded)
        }
    }
    return htmlFallback.trim()
}

/** Attachments — asal `_extract_attachments` (base64 decode, cache). */
fun extractAttachments(raw: String): Pair<List<String>, List<String>> {
    val urls = mutableListOf<String>()
    val types = mutableListOf<String>()
    val boundary = Regex("boundary=\"?([^\";\\r\\n]+)\"?", RegexOption.IGNORE_CASE)
        .find(raw)?.groupValues?.getOrNull(1) ?: return urls to types
    for (part in raw.split("--$boundary")) {
        val lower = part.lowercase()
        if ("content-disposition: attachment" !in lower && "content-disposition: inline" !in lower) continue
        if ("content-type: text/plain" in lower || "content-type: text/html" in lower) continue
        val mime = Regex("content-type:\\s*([^;\\r\\n]+)", RegexOption.IGNORE_CASE)
            .find(part)?.groupValues?.getOrNull(1)?.trim()?.lowercase() ?: "application/octet-stream"
        val filename = Regex("filename=\"?([^\";\\r\\n]+)\"?", RegexOption.IGNORE_CASE)
            .find(part)?.groupValues?.getOrNull(1)?.trim() ?: "attachment.${mime.substringAfter('/')}"
        val body = part.substringAfter("\r\n\r\n", "").ifEmpty { part.substringAfter("\n\n", "") }
        val bytes = runCatching {
            Base64.getMimeDecoder().decode(body.filter { !it.isWhitespace() })
        }.getOrNull() ?: continue
        val dir = java.io.File(System.getProperty("java.io.tmpdir") ?: "/tmp", "hermes-email")
        dir.mkdirs()
        val file = java.io.File(dir, filename)
        try {
            file.writeBytes(bytes)
        } catch (e: Exception) {
            continue
        }
        urls.add(file.absolutePath)
        types.add(mime)
    }
    return urls to types
}

private fun decodeMimeBody(body: String, partHeaders: String): String {
    val lower = partHeaders.lowercase()
    return if ("content-transfer-encoding: base64" in lower) {
        runCatching {
            String(Base64.getMimeDecoder().decode(body.filter { !it.isWhitespace() }), Charsets.UTF_8)
        }.getOrNull() ?: body
    } else {
        body
    }
}

/**
 * Compact IMAP client — asal `imaplib` ka roop (LOGIN, SELECT,
 * UID SEARCH UNSEEN, UID FETCH, UID STORE +FLAGS.SILENT).
 * Blocking socket calls; hamesha IO dispatcher se bulaya jata hai.
 */
class ImapClient(private val config: EmailAdapterConfig) {
    private var socket: Socket? = null
    private var reader: BufferedReader? = null
    private var out: OutputStream? = null
    private var tagCounter = 0

    private fun nextTag(): String = "a${++tagCounter}"

    fun connect(): Boolean {
        return try {
            val plain = Socket()
            plain.soTimeout = EMAIL_SOCKET_TIMEOUT_MS
            plain.connect(java.net.InetSocketAddress(config.imapHost, config.imapPort), EMAIL_SOCKET_TIMEOUT_MS)
            socket = if (config.imapSecurity == EmailSecurity.TLS) {
                (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(plain, config.imapHost, config.imapPort, true) as Socket
            } else {
                plain
            }
            socket?.soTimeout = EMAIL_SOCKET_TIMEOUT_MS
            reader = BufferedReader(InputStreamReader(socket!!.getInputStream(), Charsets.UTF_8))
            out = socket!!.getOutputStream()
            reader?.readLine() // greeting
            if (config.imapSecurity == EmailSecurity.STARTTLS) {
                sendCommand("STARTTLS")
                val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(socket, config.imapHost, config.imapPort, true) as Socket
                socket = tls
                reader = BufferedReader(InputStreamReader(tls.getInputStream(), Charsets.UTF_8))
                out = tls.getOutputStream()
            }
            true
        } catch (e: Exception) {
            Log.w("EmailAdapter", "IMAP connect fail: ${e.message}")
            false
        }
    }

    private fun sendCommand(cmd: String): List<String> {
        val tag = nextTag()
        out?.write("$tag $cmd\r\n".toByteArray(Charsets.UTF_8))
        out?.flush()
        val lines = mutableListOf<String>()
        while (true) {
            val line = reader?.readLine() ?: break
            lines.add(line)
            if (line.startsWith("$tag ")) break
            if (line.startsWith("* BAD") || line.startsWith("* BYE")) break
        }
        return lines
    }

    fun login(): Boolean {
        if (!connect()) return false
        val resp = sendCommand("LOGIN \"${config.address}\" \"${config.password}\"")
        return resp.any { it.contains(" OK", ignoreCase = true) }
    }

    fun selectInbox(): Boolean {
        val resp = sendCommand("SELECT INBOX")
        return resp.any { it.contains(" OK", ignoreCase = true) }
    }

    fun uidSearchUnseen(): List<Long> {
        val resp = sendCommand("UID SEARCH UNSEEN")
        val line = resp.firstOrNull { it.startsWith("* SEARCH") } ?: return emptyList()
        return line.removePrefix("* SEARCH").trim().split(Regex("\\s+"))
            .mapNotNull { it.toLongOrNull() }
    }

    /** Pre-auth header fetch — asal `_PREAUTH_FETCH` (64 KiB cap). */
    fun fetchHeader(uid: Long): String? {
        val resp = sendCommand(
            "UID FETCH $uid (BODY.PEEK[HEADER.FIELDS (FROM SUBJECT MESSAGE-ID IN-REPLY-TO DATE AUTHENTICATION-RESULTS)]<0.${EMAIL_PREAUTH_HEADER_BYTES}>)"
        )
        return resp.filter { !it.startsWith("*") && !it.startsWith("a") }
            .joinToString("\n").ifEmpty { null }
    }

    fun fetchFull(uid: Long): String? {
        val resp = sendCommand("UID FETCH $uid (RFC822)")
        return resp.filter { !it.startsWith("*") && !it.startsWith("a") }
            .joinToString("\n").ifEmpty { null }
    }

    fun markSeen(uid: Long) {
        runCatching { sendCommand("UID STORE $uid +FLAGS.SILENT (\\Seen)") }
    }

    fun close() {
        runCatching { sendCommand("LOGOUT") }
        runCatching { socket?.close() }
        socket = null
    }
}

/** Compact SMTP client — asal `smtplib` ka roop (EHLO/STARTTLS/AUTH/DATA). */
class SmtpClient(private val config: EmailAdapterConfig) {
    fun probe(): Boolean {
        var socket: Socket = connectSocket() ?: return false
        return try {
            var reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            var out = socket.getOutputStream()
            fun cmd(s: String): String {
                out.write("$s\r\n".toByteArray(Charsets.UTF_8)); out.flush()
                return reader.readLine() ?: ""
            }
            reader.readLine()
            cmd("EHLO hermes-agent")
            if (config.smtpSecurity == EmailSecurity.STARTTLS) {
                val startResp = cmd("STARTTLS")
                if (!startResp.startsWith("220")) return false
                socket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(socket, config.smtpHost, config.smtpPort, true) as Socket
                reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                out = socket.getOutputStream()
                reader.readLine()
                cmd("EHLO hermes-agent")
            }
            val auth = cmd("AUTH LOGIN")
            if (!auth.startsWith("334")) return false
            cmd(Base64.getEncoder().encodeToString(config.address.toByteArray(Charsets.UTF_8)))
            val passResp = cmd(Base64.getEncoder().encodeToString(config.password.toByteArray(Charsets.UTF_8)))
            passResp.startsWith("235")
        } catch (e: Exception) {
            false
        } finally {
            runCatching { socket.close() }
        }
    }

    fun sendMail(from: String, to: String, message: String): Boolean {
        var socket: Socket = connectSocket() ?: return false
        return try {
            var reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            var out = socket.getOutputStream()
            fun cmd(s: String): String {
                out.write("$s\r\n".toByteArray(Charsets.UTF_8)); out.flush()
                return reader.readLine() ?: ""
            }
            reader.readLine()
            cmd("EHLO hermes-agent")
            if (config.smtpSecurity == EmailSecurity.STARTTLS) {
                val startResp = cmd("STARTTLS")
                if (!startResp.startsWith("220")) return false
                socket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(socket, config.smtpHost, config.smtpPort, true) as Socket
                reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                out = socket.getOutputStream()
                reader.readLine()
                cmd("EHLO hermes-agent")
            }
            cmd("AUTH LOGIN")
            cmd(Base64.getEncoder().encodeToString(from.toByteArray(Charsets.UTF_8)))
            val authResp = cmd(Base64.getEncoder().encodeToString(config.password.toByteArray(Charsets.UTF_8)))
            if (!authResp.startsWith("235")) return false
            cmd("MAIL FROM:<$from>")
            cmd("RCPT TO:<$to>")
            cmd("DATA")
            out.write((message + "\r\n.\r\n").toByteArray(Charsets.UTF_8)); out.flush()
            val dataResp = reader.readLine() ?: ""
            cmd("QUIT")
            dataResp.startsWith("250")
        } catch (e: Exception) {
            Log.w("EmailAdapter", "SMTP send fail: ${e.message}")
            false
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun connectSocket(): Socket? {
        return try {
            val plain = Socket()
            plain.soTimeout = EMAIL_SOCKET_TIMEOUT_MS
            plain.connect(java.net.InetSocketAddress(config.smtpHost, config.smtpPort), EMAIL_SOCKET_TIMEOUT_MS)
            if (config.smtpSecurity == EmailSecurity.TLS) {
                (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(plain, config.smtpHost, config.smtpPort, true) as Socket
            } else {
                plain
            }
        } catch (e: Exception) {
            Log.w("EmailAdapter", "SMTP connect fail: ${e.message}")
            null
        }
    }
}
