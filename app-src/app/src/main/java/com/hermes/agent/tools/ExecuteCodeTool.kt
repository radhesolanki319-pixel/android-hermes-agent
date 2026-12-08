package com.hermes.agent.tools

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * `execute_code` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/code_execution_tool.py` (969 lines) — Programmatic
 * Tool Calling: model Python script likhta hai jo `hermes_tools`
 * import karke Hermes tools ko RPC se bulata hai; local backend ek
 * persistent per-conversation Python kernel hai (Unix socket par).
 * Seemayein asal jaisi: timeout default 300s, stdout 50,000 bytes
 * (40% head / 60% tail), stderr 10,000 bytes, poori stdout 5 MB tak
 * file me spill, tool-call budget 50.
 *
 * Android roop — seemit, saaf likha hai:
 * - **Python nahi hai.** Android app me Python interpreter hai hi
 *   nahi, isliye `code` ek **shell script** (`/system/bin/sh`, mksh)
 *   hoti hai — `language` "sh"/"shell"/"bash"/"mksh" chalta hai,
 *   "python" par saaf galti (terminal use karne ki salah ke saath).
 * - **RPC tools nahi hain.** Script ke andar `hermes_tools` jaisa
 *   koi import nahi milta — script sirf shell hai; tools chahiye toh
 *   model seedha tool call kare (asal ke `SANDBOX_ALLOWED_TOOLS`
 *   wale 7 tools me se file/web/terminal wale native me hain).
 * - **Sandbox wahi hai jo `terminal` ka hai:** script file
 *   `agent-files/exec/` me likhi jati hai; wahi driver script
 *   (`TerminalTool.DRIVER`) chalti hai — isliye `cd`/`export` call
 *   ke baad bhi rehte hain aur terminal ke saath **sajha** hain.
 * - **ApprovalGate** wahi hai jo terminal ka hai — `classify`
 *   me `execute_code` branch code ko `classifyCommand` se jaanchta
 *   hai (hardline kabhi nahi, dangerous par anumati).
 * - `task_id` sirf script file ka naam banane me istemal hota hai;
 *   `reset` ka koi matlab nahi (koi persistent kernel nahi — har
 *   call taaza chalti hai), natije me yeh saaf likha jata hai.
 * - `tool_calls_made` hamesha 0 hai — script ke andar koi tool call
 *   nahi hoti (RPC nahi hai); yeh chhupaya nahi, natije me dikhta hai.
 */
class ExecuteCodeTool(
    private val context: Context,
    private val fileRoot: File
) : ToolHandler {

    override val name: String = "execute_code"

    override val toolsets: Set<String> = setOf(Toolsets.CODE_EXECUTION)

    override val description: String =
        "Run a script in the app's private sandbox and return its stdout. " +
            "ANDROID FORM: the script is a SHELL script (/system/bin/sh) — there is " +
            "no Python interpreter on Android, so 'python' code is refused with a clear " +
            "error. There is no hermes_tools RPC inside the script: the script is plain " +
            "shell; to use Hermes tools, call them directly as tools instead. " +
            "cwd and exported variables persist between calls (shared with terminal). " +
            "Stdout is capped at 50,000 bytes (head/tail) with the full text spilled " +
            "to a file; stderr is capped at 10,000 bytes. Default timeout 300s (max 600s)."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "code": {
              "type": "string",
              "description": "Shell script source to execute (sh). Python is NOT available on Android — write shell, or use terminal(command=...) for one-liners."
            },
            "language": {
              "type": "string",
              "description": "Script language. Only 'sh' (also 'shell', 'bash', 'mksh') is supported on Android; 'python' is refused."
            },
            "timeout": {
              "type": "integer",
              "description": "Max seconds to wait (default: 300, max: 600). On timeout the process is killed and exit_code 124 is returned.",
              "minimum": 1
            },
            "task_id": {
              "type": "string",
              "description": "Optional id used to name the script file (agent-files/exec/code_<task_id>.sh). No persistent kernel exists on Android — every call runs fresh."
            },
            "reset": {
              "type": "boolean",
              "description": "Accepted and ignored: there is no persistent kernel on Android, so every call already starts fresh."
            }
          },
          "required": ["code"]
        }
    """.trimIndent()

    /** Script files aur spill files ka folder — sandbox ke andar. */
    private val execDir: File = File(fileRoot, EXEC_DIR_NAME)

    /** Terminal ki haalat (env/cwd files) — driver wahi padhta hai. */
    private val stateDir: File = File(context.filesDir, TerminalTool.STATE_DIR_NAME)
    private val envFile: File = File(stateDir, "env.sh")
    private val cwdFile: File = File(stateDir, "cwd.txt")

    override fun isAvailable(): Boolean {
        return try {
            File(TerminalTool.SHELL_PATH).canExecute()
        } catch (e: Exception) {
            false
        }
    }

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val code = with(ToolJson) { args.string("code") }
        if (code.isNullOrBlank()) {
            if (with(ToolJson) { args.string("command") } != null) {
                return@withContext ToolJson.error(
                    "execute_code ko 'command' mila, par use 'code' chahiye — " +
                        "shell one-liner ke liye terminal(command=...) chalao; " +
                        "script ke liye execute_code(code=...) me shell script likho"
                )
            }
            return@withContext ToolJson.error(
                "execute_code: 'code' chahiye — khaali code nahi chalega"
            )
        }
        val language = with(ToolJson) { args.string("language", "sh") }
            ?.trim()?.lowercase() ?: "sh"
        if (language == "python" || language == "python3" || language == "py") {
            return@withContext ToolJson.error(
                "execute_code: Python Android app me nahi hai — Python code nahi chal " +
                    "sakta. Shell script likho (language='sh'), ya ek-liner ke liye " +
                    "terminal(command=...) chalao"
            )
        }
        if (language != "sh" && language != "shell" && language != "bash" && language != "mksh") {
            return@withContext ToolJson.error(
                "execute_code: language '$language' Android par nahi chalti — sirf 'sh' " +
                    "(shell script) chalega; Python nahi hai"
            )
        }
        val timeoutSeconds = (with(ToolJson) { args.int("timeout", DEFAULT_TIMEOUT_SECONDS) }
            ?: DEFAULT_TIMEOUT_SECONDS).coerceIn(1, MAX_TIMEOUT_SECONDS)
        val reset = with(ToolJson) { args.bool("reset") }
        val taskId = with(ToolJson) { args.string("task_id") }
            ?.trim()?.takeIf { it.isNotBlank() }
            ?.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            ?.take(32)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().replace("-", "").take(8)

        if (!isAvailable()) {
            return@withContext ToolJson.error(
                "execute_code: shell (${TerminalTool.SHELL_PATH}) phone par nahi mila"
            )
        }
        // Script sandbox ke andar likho — model use read_file se dekh
        // bhi sakta hai (asal kernel ke script ki tarah).
        val scriptFile = try {
            execDir.mkdirs()
            val file = File(execDir, "code_$taskId.sh")
            file.writeText(code, Charsets.UTF_8)
            file
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "execute_code: script file nahi likh paya — ${e.message ?: e::class.simpleName}"
            )
        }
        val startedMs = System.currentTimeMillis()
        // Wahi driver jo terminal chalata hai — env/cwd sajha hain.
        val process = try {
            ProcessBuilder(
                TerminalTool.SHELL_PATH, "-c", TerminalTool.DRIVER,
                "sh " + scriptFile.absolutePath,
                envFile.absolutePath, currentCwd().absolutePath,
                fileRoot.absolutePath, cwdFile.absolutePath
            )
                .directory(fileRoot)
                .start()
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "execute_code: script chal nahi paya — ${e.message ?: e::class.simpleName}"
            )
        }
        // Stdout aur stderr alag-alag padho (asal jaisa) — pipe bharne
        // par process atak na jaye, isliye dono alag coroutine me.
        // Reader shuru se itne bytes rakhta hai (spill ke liye) + aakhir
        // ke bytes rolling tail me (dikhaane ke liye) — lambi output me
        // bhi asli aakhri hissa milta hai.
        val stdoutReader = async(Dispatchers.IO) {
            readCapped(process.inputStream, STDOUT_KEEP_BYTES, STDOUT_TAIL_BYTES)
        }
        val stderrReader = async(Dispatchers.IO) {
            readCapped(process.errorStream, STDERR_KEEP_BYTES, STDERR_TAIL_BYTES)
        }
        var exitCode: Int? = null
        var timedOut = false
        val deadlineMs = startedMs + timeoutSeconds * 1000L
        try {
            while (true) {
                ensureActive()
                if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    exitCode = process.exitValue()
                    break
                }
                if (System.currentTimeMillis() >= deadlineMs) {
                    timedOut = true
                    break
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            try {
                process.destroyForcibly()
            } catch (ignored: Exception) {
            }
            stdoutReader.cancel()
            stderrReader.cancel()
            throw e
        }
        if (timedOut) {
            try {
                process.destroyForcibly()
            } catch (ignored: Exception) {
            }
            stdoutReader.cancel()
            stderrReader.cancel()
            return@withContext ToolJson.ok {
                put("status", "timeout")
                put("exit_code", 124)
                put("stdout", "")
                put("stdout_truncated", false)
                put("stdout_bytes_total", 0)
                put("stdout_bytes_captured", 0)
                put("stdout_bytes_omitted", 0)
                put("stderr", "")
                put("stderr_truncated", false)
                put("tool_calls_made", 0)
                put("duration_ms", System.currentTimeMillis() - startedMs)
                put("cwd", currentCwd().absolutePath)
                put("error", "Script timed out after $timeoutSeconds seconds")
                put("note", "Timeout par process ko mara gaya (SIGKILL).")
            }
        }
        val stdoutOut = try {
            stdoutReader.await()
        } catch (e: Exception) {
            CappedOutput(byteArrayOf(), byteArrayOf(), 0L)
        }
        val stderrOut = try {
            stderrReader.await()
        } catch (e: Exception) {
            CappedOutput(byteArrayOf(), byteArrayOf(), 0L)
        }
        val durationMs = System.currentTimeMillis() - startedMs
        val (stdoutShown, stdoutTruncated, spillRel, spillCapped) =
            truncateStdout(stdoutOut)
        val (stderrShown, stderrTruncated) = truncateStderr(stderrOut)
        val scriptRel = "$EXEC_DIR_NAME/code_$taskId.sh"
        ToolJson.ok {
            put("status", if (exitCode == 0) "completed" else "failed")
            put("exit_code", exitCode ?: -1)
            put("stdout", stdoutShown)
            put("stdout_truncated", stdoutTruncated)
            put("stdout_bytes_total", stdoutOut.total)
            put("stdout_bytes_captured", MAX_STDOUT_BYTES.toLong().coerceAtMost(stdoutOut.total))
            put("stdout_bytes_omitted", (stdoutOut.total - MAX_STDOUT_BYTES).coerceAtLeast(0))
            if (spillRel != null) put("stdout_spill_path", spillRel)
            put("stderr", stderrShown)
            put("stderr_truncated", stderrTruncated)
            put("tool_calls_made", 0)
            put("duration_ms", durationMs)
            put("cwd", currentCwd().absolutePath)
            put("script_path", scriptRel)
            if (exitCode != null && exitCode != 0) {
                put("error", "script exit code $exitCode se khatm hua")
            }
            val note = buildString {
                if (reset) {
                    append("reset=true diya tha — Android par koi persistent kernel nahi, ")
                    append("har call waise bhi taaza chalti hai. ")
                }
                if (stdoutTruncated) {
                    append("stdout kata gaya (50,000 bytes cap) — poora output $spillRel me hai, ")
                    append("read_file se padho, dobara mat chalao. ")
                    if (spillCapped) {
                        append("Spill file khud ${STDOUT_KEEP_BYTES} bytes par kati hai — ")
                        append("us se zyada output ka beech wala hissa nahi bacha. ")
                    }
                }
            }.trim()
            if (note.isNotEmpty()) put("note", note)
        }
    }

    /**
     * Ek stream ka kata hua roop: shuru se `keepBytes` tak rakhe hue
     * bytes (spill ke liye) + aakhir ke `tailBytes` (rolling tail —
     * lambi output me bhi asli aakhri hissa) + kul bytes.
     */
    private class CappedOutput(
        val kept: ByteArray,
        val tail: ByteArray,
        val total: Long
    )

    private fun readCapped(
        stream: java.io.InputStream,
        keepBytes: Int,
        tailBytes: Int
    ): CappedOutput {
        val kept = ByteArrayOutputStream()
        val tailBuf = ByteArray(tailBytes)
        var tailPos = 0
        var total = 0L
        val buffer = ByteArray(READ_CHUNK_BYTES)
        try {
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                total += read
                val room = keepBytes - kept.size()
                if (room > 0) {
                    kept.write(buffer, 0, minOf(read, room))
                }
                // Rolling tail — circular buffer me aakhri bytes.
                var off = 0
                var left = read
                while (left > 0) {
                    val chunk = minOf(left, tailBytes - tailPos)
                    System.arraycopy(buffer, off, tailBuf, tailPos, chunk)
                    tailPos = (tailPos + chunk) % tailBytes
                    off += chunk
                    left -= chunk
                }
            }
        } catch (ignored: Exception) {
        }
        val tail = when {
            total == 0L -> byteArrayOf()
            total <= tailBytes -> tailBuf.copyOfRange(0, total.toInt())
            else -> {
                // Sabse purana byte tailPos par hai — wahi se kram me jodo.
                val out = ByteArray(tailBytes)
                val first = tailBytes - tailPos
                System.arraycopy(tailBuf, tailPos, out, 0, first)
                System.arraycopy(tailBuf, 0, out, first, tailPos)
                out
            }
        }
        return CappedOutput(kept.toByteArray(), tail, total)
    }

    /**
     * Stdout katao — asal jaisa: 50,000 bytes cap, 40% head + 60% tail.
     * Kata ho toh rakhi hui output spill file me likho (digest-naam,
     * dobara chalane par wahi file).
     * Wapas: (dikhaane wala text, kata?, spill path ya null, spill kata?).
     */
    private fun truncateStdout(out: CappedOutput): Quadruple<String, Boolean, String?, Boolean> {
        if (out.total <= MAX_STDOUT_BYTES) {
            return Quadruple(
                String(out.kept, Charsets.UTF_8), false, null, false
            )
        }
        val omitted = out.total - MAX_STDOUT_BYTES
        val headBytes = out.kept.copyOfRange(0, STDOUT_HEAD_BYTES)
        val shown = String(headBytes, Charsets.UTF_8) +
            "\n... [stdout kata gaya: $omitted bytes chhode gaye; poora output spill file me hai] ...\n" +
            String(out.tail, Charsets.UTF_8)
        val spillCapped = out.total > STDOUT_KEEP_BYTES
        val spillRel = try {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(out.kept)
                .joinToString("") { "%02x".format(it) }.take(12)
            execDir.mkdirs()
            File(execDir, "stdout-$digest.txt").writeBytes(out.kept)
            "$EXEC_DIR_NAME/stdout-$digest.txt"
        } catch (e: Exception) {
            null
        }
        return Quadruple(shown, true, spillRel, spillCapped)
    }

    /** Stderr katao — 10,000 bytes cap, 40% head + 60% tail (stdout jaisa). */
    private fun truncateStderr(out: CappedOutput): Pair<String, Boolean> {
        if (out.total <= MAX_STDERR_BYTES) {
            return String(out.kept, Charsets.UTF_8) to false
        }
        val omitted = out.total - MAX_STDERR_BYTES
        val headBytes = out.kept.copyOfRange(0, STDERR_HEAD_BYTES)
        return (
            String(headBytes, Charsets.UTF_8) +
                "\n... [stderr kata gaya: $omitted bytes chhode gaye] ...\n" +
                String(out.tail, Charsets.UTF_8)
            ) to true
    }

    /** Abhi ka session cwd — terminal wali state file se. */
    private fun currentCwd(): File {
        val saved = try {
            if (cwdFile.exists()) cwdFile.readText(Charsets.UTF_8).trim() else ""
        } catch (e: Exception) {
            ""
        }
        if (saved.isBlank()) return fileRoot
        val candidate = try {
            File(saved).canonicalFile
        } catch (e: Exception) {
            return fileRoot
        }
        val root = try {
            fileRoot.canonicalFile
        } catch (e: Exception) {
            fileRoot
        }
        val inside = candidate == root ||
            candidate.path.startsWith(root.path + File.separator)
        return if (inside && candidate.exists() && candidate.isDirectory) candidate else fileRoot
    }

    /** Kotlin me 4-value wapas ke liye chhota holder (Triple sirf 3 deta hai). */
    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        /** Script + spill files ka folder (sandbox ke andar). */
        const val EXEC_DIR_NAME: String = "exec"

        /** Timeout — default 300s (asal), zyada se zyada 600s (terminal jaisa). */
        const val DEFAULT_TIMEOUT_SECONDS: Int = 300
        const val MAX_TIMEOUT_SECONDS: Int = 600

        /** Stdout cap — asal (50,000 bytes; 40% head / 60% tail). */
        const val MAX_STDOUT_BYTES: Int = 50_000
        const val STDOUT_HEAD_BYTES: Int = 20_000
        const val STDOUT_TAIL_BYTES: Int = 30_000

        /** Stderr cap — asal (10,000 bytes; 40% head / 60% tail). */
        const val MAX_STDERR_BYTES: Int = 10_000
        const val STDERR_HEAD_BYTES: Int = 4_000
        const val STDERR_TAIL_BYTES: Int = 6_000

        /** Reader me rakhne ki seema (spill ke liye; terminal ke foreground jaisi). */
        const val STDOUT_KEEP_BYTES: Int = 2_000_000
        const val STDERR_KEEP_BYTES: Int = 100_000
        const val READ_CHUNK_BYTES: Int = 8192
    }
}
