package com.hermes.agent.tools

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.hermes.agent.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Background process registry — PARITY_LIST §6a (`process_manage`).
 *
 * Asal roop: `tools/process_registry.py` (2,789 lines) + `process_registry_*.py`
 * ke saathi. Yaha sirf woh hissa hai jo Android par ban sakta hai:
 * - background me chala process, uski output ek log file me
 * - poll (nayi output), log (poori output, page wali), wait (khatm hone
 *   tak ruko), kill (pehle SIGTERM, phir SIGKILL), write/submit (stdin),
 *   close (stdin par EOF), list
 * - khatm hone par notification (notify=true ho toh), watch pattern par
 *   notification (ek pattern par ek baar), heartbeat notification
 * - handoff NAHI hai — woh subagent ka kaam hai, subagent abhi nahi bana
 *   (PARITY_LIST §1 🔨); `process_manage` us par saaf galti deta hai.
 *
 * Android wali seema (saaf likhi):
 * - Process app ke saath marta hai — app band ho ya system use maar de,
 *   background process bhi khatm (asal ka 7-din retention yaha nahi;
 *   log files zaroor rehti hain, registry me taaza 64 natije).
 * - PTY nahi hai — interactive CLI `write`/`submit` se chalao, par jo
 *   CLI khud TTY maangta hai woh seedha mana kar dega.
 * - `Process.pid()` API 26+ hai — minSdk 26 hai, isliye seedha chalta hai.
 */
enum class BackgroundProcessStatus {
    RUNNING, COMPLETED, FAILED, KILLED, TIMED_OUT
}

class BackgroundProcess(
    val id: String,
    val command: String,
    val pid: Long?,
    val startedAtMs: Long,
    val logFile: File,
    val notifyOnComplete: Boolean,
    val watchPatterns: List<String>,
    val heartbeatSeconds: Int,
    val persistOnRelease: Boolean,
    val process: Process
) {
    @Volatile var status: BackgroundProcessStatus = BackgroundProcessStatus.RUNNING
    @Volatile var exitCode: Int? = null
    @Volatile var endedAtMs: Long? = null
    /** Log ki seema (1 MB) paar hone par kitne bytes chhode gaye. */
    @Volatile var outputDroppedBytes: Long = 0
    @Volatile var lastPollCharOffset: Int = 0
    @Volatile var lastHeartbeatCharOffset: Int = 0
    @Volatile var killedByUs: Boolean = false
    @Volatile var stdinClosed: Boolean = false

    val matchedPatterns: MutableSet<String> =
        Collections.synchronizedSet(HashSet<String>())

    @Volatile var lastWatchNotifyMs: Long = 0

    var readerJob: Job? = null
    var heartbeatJob: Job? = null

    /** Log file par likhai/padhai ka lock (reader + poll/log ek saath). */
    val fileLock: Any = Any()
    var logWriter: BufferedWriter? = null

    fun isRunning(): Boolean = status == BackgroundProcessStatus.RUNNING
}

class ProcessRegistry(
    private val context: Context,
    private val scope: CoroutineScope
) {
    /** Background processes ki output — filesDir/terminal-output/. */
    private val logDir: File = File(context.filesDir, OUTPUT_DIR_NAME)

    private val sessions = ConcurrentHashMap<String, BackgroundProcess>()

    init {
        try {
            logDir.mkdirs()
        } catch (ignored: Exception) {
        }
    }

    /**
     * Chalu process ko registry me darj karo aur uski output padhna shuru
     * karo. Reader coroutine appScope me chalti hai (process ke saath
     * marti nahi — app ke band hone par scope bhi khatm).
     */
    fun register(
        process: Process,
        command: String,
        notifyOnComplete: Boolean,
        watchPatterns: List<String>,
        heartbeatSeconds: Int,
        persistOnRelease: Boolean
    ): BackgroundProcess {
        val id = "proc_" + UUID.randomUUID().toString().replace("-", "").take(12)
        // Process.pid() compile-time par Android ke stub me nahi milta,
        // isliye reflection se — API 26+ runtime par maujood hai.
        val pid = try {
            Process::class.java.getMethod("pid").invoke(process) as? Long
        } catch (e: Exception) {
            null
        }
        val logFile = File(logDir, "$id.log")
        val session = BackgroundProcess(
            id = id,
            command = command,
            pid = pid,
            startedAtMs = System.currentTimeMillis(),
            logFile = logFile,
            notifyOnComplete = notifyOnComplete,
            watchPatterns = watchPatterns,
            heartbeatSeconds = heartbeatSeconds,
            persistOnRelease = persistOnRelease,
            process = process
        )
        sessions[id] = session
        session.readerJob = scope.launch(Dispatchers.IO) { readLoop(session) }
        if (heartbeatSeconds >= MIN_HEARTBEAT_SECONDS) {
            session.heartbeatJob = scope.launch(Dispatchers.IO) { heartbeatLoop(session) }
        }
        return session
    }

    /** Session dhoondho — poora id ya uska anokha aage wala hissa (asal jaisa). */
    fun resolve(idOrPrefix: String): BackgroundProcess? {
        val key = idOrPrefix.trim()
        if (key.isEmpty()) return null
        sessions[key]?.let { return it }
        val matches = sessions.values.filter { session ->
            session.id.startsWith(key) || session.id.removePrefix("proc_").startsWith(key)
        }
        return if (matches.size == 1) matches[0] else null
    }

    /** Saare sessions, taaza pehle. */
    fun list(): List<BackgroundProcess> =
        sessions.values.sortedByDescending { it.startedAtMs }

    /** Poll — halat + pichle poll ke baad ki nayi output. */
    fun pollJson(session: BackgroundProcess): String {
        val newText = readNewOutput(session, poll = true)
        return ToolJson.ok {
            put("session_id", session.id)
            put("command", session.command)
            put("status", session.status.name.lowercase())
            put("running", session.isRunning())
            session.exitCode?.let { put("exit_code", it) } ?: put("exit_code", JsonNull)
            put("output", newText)
            put("output_chars_total", logTextLength(session))
            if (session.outputDroppedBytes > 0) {
                put("note", "Log 1 MB se zyada ho gaya — ${session.outputDroppedBytes} bytes chhode gaye.")
            }
        }
    }

    /** Log — poori output, line offset/limit ke saath (default aakhri 200). */
    fun logJson(session: BackgroundProcess, offset: Int?, limit: Int?): String {
        val lines = readLogLines(session)
        val take = (limit ?: DEFAULT_LOG_LINES).coerceIn(1, MAX_LOG_LINES)
        val page = if (offset == null) {
            lines.takeLast(take)
        } else {
            lines.drop(offset.coerceAtLeast(0)).take(take)
        }
        val startLine = if (offset == null) (lines.size - page.size).coerceAtLeast(0) else offset
        return ToolJson.ok {
            put("session_id", session.id)
            put("command", session.command)
            put("status", session.status.name.lowercase())
            put("running", session.isRunning())
            session.exitCode?.let { put("exit_code", it) } ?: put("exit_code", JsonNull)
            put("total_lines", lines.size)
            put("offset", startLine)
            put("count", page.size)
            put("lines", buildJsonArray { for (line in page) add(JsonPrimitive(line)) })
            if (session.outputDroppedBytes > 0) {
                put("note", "Log 1 MB se zyada ho gaya — ${session.outputDroppedBytes} bytes chhode gaye.")
            }
        }
    }

    /** Wait — khatm hone tak ruko ya timeout (default 300s, zyada se zyada 3600s). */
    suspend fun waitJson(session: BackgroundProcess, timeoutSeconds: Int?): String {
        val timeout = (timeoutSeconds ?: DEFAULT_WAIT_SECONDS).coerceIn(1, MAX_WAIT_SECONDS)
        withTimeoutOrNull(timeout * 1000L) {
            session.readerJob?.join()
        }
        // Timeout par bhi yahi natija — partial output ke saath (asal jaisa);
        // `running` field batata hai ki process abhi chal raha hai ya nahi.
        return pollJson(session)
    }

    /** Kill — pehle SIGTERM (destroy), 5s baad bhi zinda ho toh SIGKILL. */
    fun killJson(session: BackgroundProcess): String {
        if (!session.isRunning()) {
            return ToolJson.ok {
                put("session_id", session.id)
                put("command", session.command)
                put("status", session.status.name.lowercase())
                put("running", false)
                session.exitCode?.let { put("exit_code", it) } ?: put("exit_code", JsonNull)
                put("note", "Process pehle hi khatm ho chuka tha.")
            }
        }
        session.killedByUs = true
        session.status = BackgroundProcessStatus.KILLED
        session.heartbeatJob?.cancel()
        try {
            session.process.destroy()
            val exited = session.process.waitFor(KILL_GRACE_SECONDS, TimeUnit.SECONDS)
            if (!exited) {
                session.process.destroyForcibly()
                session.process.waitFor(KILL_FORCE_WAIT_SECONDS, TimeUnit.SECONDS)
            }
        } catch (e: Exception) {
            // destroy par galti — reader loop finalize karega.
        }
        session.endedAtMs = System.currentTimeMillis()
        return ToolJson.ok {
            put("session_id", session.id)
            put("command", session.command)
            put("status", "killed")
            put("running", false)
            put("output", readNewOutput(session, poll = true).take(POLL_OUTPUT_CAP_CHARS))
            put("note", "Process roka gaya (pehle SIGTERM, na ruke toh SIGKILL).")
        }
    }

    /** Stdin par likho — submit=true par aakhir me Enter (\n) judta hai. */
    fun writeStdinJson(session: BackgroundProcess, data: String, submit: Boolean): String {
        if (!session.isRunning()) {
            return ToolJson.error("process '${session.id}' chal nahi raha — stdin band hai")
        }
        if (session.stdinClosed) {
            return ToolJson.error("process '${session.id}' ka stdin band ho chuka hai (close hua tha)")
        }
        return try {
            val text = if (submit) data + "\n" else data
            synchronized(session) {
                session.process.outputStream.write(text.toByteArray(Charsets.UTF_8))
                session.process.outputStream.flush()
            }
            ToolJson.ok {
                put("session_id", session.id)
                put("status", "ok")
                put("wrote_chars", text.length)
                if (submit) put("note", "Enter ke saath bheja gaya.")
            }
        } catch (e: Exception) {
            ToolJson.error("stdin par likh nahi paye: ${e.message ?: e::class.simpleName}")
        }
    }

    /** Stdin band karo (EOF) — interactive CLI ko aage badhata hai. */
    fun closeStdinJson(session: BackgroundProcess): String {
        if (!session.isRunning()) {
            return ToolJson.error("process '${session.id}' chal nahi raha — stdin pehle hi band hai")
        }
        if (session.stdinClosed) {
            return ToolJson.error("process '${session.id}' ka stdin pehle hi band hai")
        }
        return try {
            synchronized(session) {
                session.process.outputStream.close()
                session.stdinClosed = true
            }
            ToolJson.ok {
                put("session_id", session.id)
                put("status", "ok")
                put("note", "stdin band kar diya (EOF) — process ko ab aur input nahi milega.")
            }
        } catch (e: Exception) {
            ToolJson.error("stdin band nahi kar paye: ${e.message ?: e::class.simpleName}")
        }
    }

    /** List ka JSON — har process ki halat + output ki aakhri jhalak. */
    fun listJson(): String {
        val all = list()
        return ToolJson.ok {
            put("count", all.size)
            put("processes", buildJsonArray {
                for (session in all) {
                    add(buildJsonObject {
                        put("session_id", session.id)
                        put("command", session.command)
                        put("status", session.status.name.lowercase())
                        put("running", session.isRunning())
                        session.exitCode?.let { put("exit_code", it) }
                            ?: put("exit_code", JsonNull)
                        put("started_at_ms", session.startedAtMs)
                        put("output_tail", readLogTail(session, 500))
                    })
                }
            })
            if (all.isEmpty()) {
                put("message", "Koi background process nahi hai.")
            }
        }
    }

    // ------------------------------------------------------------------
    // Reader loop — process ki output log file me, pattern + khatm par
    // notification. Yeh asal `process_registry.py` ke heartbeat/watch
    // wale hisse ka chhota roop hai.
    // ------------------------------------------------------------------

    private suspend fun readLoop(session: BackgroundProcess) {
        val writer = try {
            session.logWriter = BufferedWriter(
                OutputStreamWriter(FileOutputStream(session.logFile, true), Charsets.UTF_8)
            )
            session.logWriter
        } catch (e: Exception) {
            null
        }
        val buffer = CharArray(READ_CHUNK_CHARS)
        var lineBuffer = StringBuilder()
        try {
            val reader = session.process.inputStream.bufferedReader(Charsets.UTF_8)
            while (true) {
                val read = try {
                    reader.read(buffer)
                } catch (e: Exception) {
                    -1
                }
                if (read <= 0) break
                val chunk = String(buffer, 0, read)
                appendChunk(session, writer, chunk)
                // Watch patterns — line poori hote hi jaanch (ek pattern
                // par ek notification; 15s me ek se zyada nahi).
                lineBuffer.append(chunk)
                var nl = lineBuffer.indexOf('\n')
                while (nl >= 0) {
                    val line = lineBuffer.substring(0, nl)
                    checkWatchPatterns(session, line)
                    lineBuffer.delete(0, nl + 1)
                    nl = lineBuffer.indexOf('\n')
                }
            }
            if (lineBuffer.isNotEmpty()) {
                checkWatchPatterns(session, lineBuffer.toString())
            }
        } catch (e: Exception) {
            // Reader ki gadbad — process ka natija phir bhi finalize hoga.
        } finally {
            try {
                writer?.flush()
                writer?.close()
            } catch (ignored: Exception) {
            }
            session.logWriter = null
        }
        // Process khatm — exit code pakdo (EOF ke baad turant milta hai).
        val exitCode = try {
            session.process.waitFor()
        } catch (e: Exception) {
            null
        }
        session.exitCode = exitCode
        session.endedAtMs = System.currentTimeMillis()
        if (!session.killedByUs) {
            session.status = if (exitCode == 0) {
                BackgroundProcessStatus.COMPLETED
            } else {
                BackgroundProcessStatus.FAILED
            }
        }
        session.heartbeatJob?.cancel()
        // Khud kill kiya ho toh notification nahi — kill ka natija
        // killJson me hi mil gaya tha.
        if (session.notifyOnComplete && !session.killedByUs) {
            notifyCompleted(session)
        }
        prune()
    }

    private fun appendChunk(
        session: BackgroundProcess,
        writer: BufferedWriter?,
        chunk: String
    ) {
        if (writer == null) return
        synchronized(session.fileLock) {
            try {
                val currentSize = session.logFile.length()
                if (currentSize >= MAX_LOG_BYTES) {
                    session.outputDroppedBytes += chunk.toByteArray(Charsets.UTF_8).size
                    return
                }
                writer.write(chunk)
                writer.flush()
            } catch (ignored: Exception) {
            }
        }
    }

    private fun checkWatchPatterns(session: BackgroundProcess, line: String) {
        if (session.watchPatterns.isEmpty() || !session.isRunning()) return
        val now = System.currentTimeMillis()
        if (now - session.lastWatchNotifyMs < WATCH_NOTIFY_MIN_INTERVAL_MS) return
        for (pattern in session.watchPatterns) {
            if (pattern in session.matchedPatterns) continue
            val matched = try {
                Regex(pattern).containsMatchIn(line)
            } catch (e: Exception) {
                line.contains(pattern)
            }
            if (matched) {
                session.matchedPatterns += pattern
                session.lastWatchNotifyMs = now
                notify(
                    title = "Terminal: pattern mila (${session.id})",
                    text = "‘$pattern’ — ${line.take(300)}",
                    id = session.id
                )
            }
        }
    }

    private suspend fun heartbeatLoop(session: BackgroundProcess) {
        val intervalMs = session.heartbeatSeconds * 1000L
        while (session.isRunning()) {
            delay(intervalMs)
            if (!session.isRunning()) break
            val newText = readNewOutput(session, poll = false, forHeartbeat = true)
            if (newText.isNotBlank()) {
                notify(
                    title = "Terminal: abhi chal raha hai (${session.id})",
                    text = newText.take(500),
                    id = session.id
                )
            }
        }
    }

    /** Poll/heartbeat ke liye pichli baar se nayi output (chars ke hisaab se). */
    private fun readNewOutput(
        session: BackgroundProcess,
        poll: Boolean,
        forHeartbeat: Boolean = false
    ): String {
        val text = readLogText(session)
        val offset = if (forHeartbeat) session.lastHeartbeatCharOffset else session.lastPollCharOffset
        val fresh = if (offset < text.length) text.substring(offset) else ""
        if (forHeartbeat) {
            session.lastHeartbeatCharOffset = text.length
        }
        if (poll) {
            session.lastPollCharOffset = text.length
        }
        return if (fresh.length > POLL_OUTPUT_CAP_CHARS) {
            fresh.takeLast(POLL_OUTPUT_CAP_CHARS) +
                "\n... [output bahut lambi thi — aakhri $POLL_OUTPUT_CAP_CHARS chars dikhaye gaye] ..."
        } else {
            fresh
        }
    }

    private fun readLogText(session: BackgroundProcess): String {
        synchronized(session.fileLock) {
            return try {
                if (session.logFile.exists()) session.logFile.readText(Charsets.UTF_8) else ""
            } catch (e: Exception) {
                ""
            }
        }
    }

    private fun logTextLength(session: BackgroundProcess): Int =
        readLogText(session).length

    private fun readLogLines(session: BackgroundProcess): List<String> {
        synchronized(session.fileLock) {
            return try {
                if (session.logFile.exists()) session.logFile.readLines(Charsets.UTF_8) else emptyList()
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    private fun readLogTail(session: BackgroundProcess, chars: Int): String {
        val text = readLogText(session)
        return if (text.length > chars) text.takeLast(chars) else text
    }

    private fun notifyCompleted(session: BackgroundProcess) {
        val tail = readLogTail(session, 500)
        val ok = session.status == BackgroundProcessStatus.COMPLETED
        val title = if (ok) {
            "Terminal: kaam poora (${session.id})"
        } else {
            "Terminal: kaam fail (${session.id})"
        }
        val text = buildString {
            append(session.command.take(200))
            append(" — exit code ${session.exitCode ?: "?"}")
            if (tail.isNotBlank()) {
                append("\n")
                append(tail)
            }
        }
        notify(title, text, session.id)
    }

    /** Taaza 64 natije rakho — purane khatm hue sessions ki files mit jati hain. */
    private fun prune() {
        val done = sessions.values
            .filter { !it.isRunning() }
            .sortedBy { it.endedAtMs ?: it.startedAtMs }
        if (done.size <= MAX_RETAINED_SESSIONS) return
        for (old in done.dropLast(MAX_RETAINED_SESSIONS)) {
            sessions.remove(old.id)
            try {
                old.logFile.delete()
            } catch (ignored: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Notification — CronRunner ke pattern jaisi (channel + MainActivity).
    // Anumati na ho toh chup — natija registry me hai hi.
    // ------------------------------------------------------------------

    private fun notify(title: String, text: String, id: String) {
        try {
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            createChannel(manager)
            val openApp = PendingIntent.getActivity(
                context,
                id.hashCode(),
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text.take(200))
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .build()
            manager.notify(NOTIFICATION_ID_BASE + (id.hashCode() and 0xFFFF), notification)
        } catch (ignored: Exception) {
        }
    }

    private fun createChannel(manager: NotificationManager) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Terminal",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply { description = "Background terminal commands ke natije" }
        manager.createNotificationChannel(channel)
    }

    companion object {
        /** Background output ka folder — filesDir ke andar. */
        const val OUTPUT_DIR_NAME: String = "terminal-output"

        /** Ek log file ki zyada se zyada size (uske baad output chhodi jati hai). */
        const val MAX_LOG_BYTES: Long = 1_000_000L

        /** Registry me zyada se zyada kitne khatm hue natije rakhe jayein. */
        const val MAX_RETAINED_SESSIONS: Int = 64

        /** Poll par ek baar me zyada se zyada kitne chars. */
        const val POLL_OUTPUT_CAP_CHARS: Int = 20_000

        /** Log action: default aakhri 200 lines, zyada se zyada 1000. */
        const val DEFAULT_LOG_LINES: Int = 200
        const val MAX_LOG_LINES: Int = 1000

        /** Wait: default 300s, zyada se zyada 3600s. */
        const val DEFAULT_WAIT_SECONDS: Int = 300
        const val MAX_WAIT_SECONDS: Int = 3600

        /** Reader chunk (chars). */
        const val READ_CHUNK_CHARS: Int = 8192

        /** Kill: SIGTERM ke baad SIGKILL se pehle kitni der (seconds). */
        const val KILL_GRACE_SECONDS: Long = 5
        const val KILL_FORCE_WAIT_SECONDS: Long = 2

        /** Watch pattern notification: ek process par 15s me ek se zyada nahi. */
        const val WATCH_NOTIFY_MIN_INTERVAL_MS: Long = 15_000L

        /** Heartbeat: 60s se kam nahi (asal clamp). */
        const val MIN_HEARTBEAT_SECONDS: Int = 60

        private const val CHANNEL_ID = "hermes_terminal"
        private const val NOTIFICATION_ID_BASE = 910_000
    }
}
