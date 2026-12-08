package com.hermes.agent.tools

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * `terminal` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/terminal_tool.py` (1,648 lines + `terminal_tool_*.py`
 * ke saathi) + `tools/environments/local.py` ka local backend. Android
 * par sirf LOCAL backend ka seemit roop ban sakta hai — Docker/SSH/Modal
 * (§6c) alag hisse hain.
 *
 * Yeh roop kaise chalta hai (Android ki haqiqat):
 * - Shell `/system/bin/sh` (Android ka mksh) `ProcessBuilder` se chalta
 *   hai — koi root/sudo nahi, koi apt nahi, koi dusri app ki files nahi.
 * - Dairah app ke private `agent-files` folder tak hai (FileSandbox) —
 *   `workdir` aur har command ka cwd uske andar hi rehta hai; bahar
 *   jaane par wapas root par lauta diya jata hai.
 * - `cd`/`export` call ke baad bhi rehte hain (asal jaisa): har run ek
 *   chhota driver script chalata hai jo pehle pichli env file source
 *   karta hai, phir command `eval` se chalata hai, aur EXIT trap se
 *   `pwd` + `export -p` wapas likh deta hai. `exit`/`exec` wale command
 *   par trap nahi chalta — us haal me cwd/env nahi bachta (saaf likha).
 * - PTY NAHI hai — Android app ko PTY nahi milta; `pty=true` par saaf
 *   galti. Interactive CLI `terminal(background=true)` + `process_manage`
 *   ke `write`/`submit` se chalao.
 * - Output 100,000 chars par kata jata hai (asal `max_result_size_chars`
 *   jaisa) — poori output `agent-files/terminal-output/term_<id>.txt`
 *   me rehti hai, model `read_file` se padh sakta hai.
 * - Foreground timeout default 180s, zyada se zyada 600s (asal
 *   `FOREGROUND_MAX_TIMEOUT`); usse zyada par command khud-ba-khud
 *   background me chala jata hai, notify ke saath (asal vyavhaar).
 * - Khatarnak command ApprovalGate se guzarta hai (`classifyCommand` —
 *   hardline kabhi nahi, dangerous par user ki anumati; anumati ka
 *   dialog UI abhi nahi bana, isliye dangerous par 5-min timeout ke
 *   baad mana ho jata hai — WAITING_USER jaisa hi, PROGRESS.md dekho).
 *
 * Koi secret kabhi command ki env me nahi daala jata — provider keys
 * Keystore me rehti hain (asal `secret_scope` ka khayal).
 */
class TerminalTool(
    private val context: Context,
    private val fileRoot: File,
    private val registry: ProcessRegistry
) : ToolHandler {

    override val name: String = "terminal"

    override val toolsets: Set<String> = setOf(Toolsets.TERMINAL)

    override val description: String =
        "Execute shell commands in the app's private sandbox (/system/bin/sh; " +
            "working directory is the agent-files folder). Filesystem, current " +
            "working directory, and exported environment variables persist between calls.\n\n" +
            "Do NOT use cat/head/tail (use read_file), grep/rg/find/ls (use search_files), " +
            "sed/awk (use patch), or echo/heredoc file creation (use write_file). Reserve " +
            "terminal for: builds, installs, git, processes, scripts, network, package " +
            "managers — anything that needs a shell. Output is auto-truncated with the " +
            "full text saved to a file — never pipe through tail/head to shorten it.\n\n" +
            "Foreground (default): returns INSTANTLY when the command finishes, even with a " +
            "high timeout — set timeout generously for long builds and fixed waits. " +
            "Background: set background=true (returns a session_id) only for commands that " +
            "must keep running independently after this tool call returns; add notify=true " +
            "for bounded tasks, leave silent only for servers/daemons that never exit. " +
            "Manage with process_manage(action='poll'/'wait'/'kill'/'write'/'submit'/'close').\n" +
            "Working directory: use 'workdir' for per-command cwd; when a command changes " +
            "the session cwd (cd, pushd), trust the result's \"cwd\" field instead of " +
            "prefixing every command with 'cd'.\n\n" +
            "Android limits (do not work around them): NO root/sudo, NO apt or system " +
            "package installs, NO access outside the agent-files sandbox, NO PTY " +
            "(pty=true is refused; drive interactive CLIs with process_manage write/submit), " +
            "and a background process dies with the app. 'export' persists between calls; " +
            "a command that runs 'exit' or 'exec' does not persist cwd/env."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "command": {
              "type": "string",
              "description": "The shell command to execute"
            },
            "background": {
              "type": "boolean",
              "description": "Run in the background, returning a session_id. Pair with notify=true for anything with a defined end (tests, builds, deploys) — without it the process runs silently. Only servers/watchers/daemons that never exit should stay silent. Short commands: prefer foreground with a generous timeout.",
              "default": false
            },
            "timeout": {
              "type": "integer",
              "description": "Max seconds to wait (default: 180, foreground max: 600). Returns INSTANTLY when command finishes — set high for long tasks, you won't wait unnecessarily. A foreground timeout above 600s runs the command as a tracked background process with notify_on_complete=true instead (the result says so; do not re-run it).",
              "minimum": 1
            },
            "workdir": {
              "type": "string",
              "description": "Working directory for this command (absolute path, inside the agent-files sandbox). Defaults to the session working directory."
            },
            "pty": {
              "type": "boolean",
              "description": "With background=true: run in a pseudo-terminal for interactive CLI tools. NOT supported on Android — pty=true is always refused; use process_manage write/submit instead.",
              "default": false
            },
            "notify": {
              "description": "With background=true: notify=true fires exactly one notification when the process exits (the right choice for nearly every bounded task — builds, tests, deploys). notify=['pattern', ...] instead notifies when a line matches a pattern — ONLY for one-shot readiness signals on processes that never exit (e.g. ['Application startup complete']). Omit for silent daemons.",
              "anyOf": [
                {"type": "boolean"},
                {"type": "array", "items": {"type": "string"}}
              ]
            },
            "heartbeat": {
              "type": "integer",
              "minimum": 0,
              "default": 0,
              "description": "0 disables. With background=true: also notify every N seconds (positive values are clamped to min 60) with the output produced since the last notice; a tick with no new output is skipped. For bounded jobs you must react to mid-run — never for servers or watchers; implies notify=true. Ignored on foreground commands."
            },
            "persist_on_release": {
              "type": "boolean",
              "default": false,
              "description": "With background=true: keep the process alive across agent lifecycle cleanup (session end, /new, context compression, error recovery, max-iteration stop). Use ONLY for long-running jobs the user explicitly wants to outlive the conversation; it still dies with the host process, and the user (or a later turn via process kill) can stop it on purpose. Default false."
            }
          },
          "required": ["command"]
        }
    """

    /** Terminal ki haalat — filesDir/terminal-state/ (sandbox se alag). */
    private val stateDir: File = File(context.filesDir, STATE_DIR_NAME)
    private val envFile: File = File(stateDir, "env.sh")
    private val cwdFile: File = File(stateDir, "cwd.txt")

    override fun isAvailable(): Boolean {
        return try {
            File(SHELL_PATH).canExecute()
        } catch (e: Exception) {
            false
        }
    }

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val command = with(ToolJson) { args.string("command") }
        if (command.isNullOrBlank()) {
            if (with(ToolJson) { args.string("code") } != null) {
                return ToolJson.error(
                    "terminal received a 'code' parameter, but it requires a shell " +
                        "command in 'command'. Use execute_code(code=...) for Python; " +
                        "for shell, retry as terminal(command=...)."
                )
            }
            return ToolJson.error("terminal: 'command' chahiye — khaali command nahi chalega")
        }
        var background = with(ToolJson) { args.bool("background") }
        val timeoutRaw = with(ToolJson) { args.int("timeout") }
        val timeout = (timeoutRaw ?: DEFAULT_TIMEOUT_SECONDS).coerceAtLeast(1)
        val workdirArg = with(ToolJson) { args.string("workdir") }
        val pty = with(ToolJson) { args.bool("pty") }
        val persistOnRelease = with(ToolJson) { args.bool("persist_on_release") }
        var heartbeat = with(ToolJson) { args.int("heartbeat") } ?: 0
        if (args["heartbeat"] != null && with(ToolJson) { args.int("heartbeat") } == null) {
            return ToolJson.error("heartbeat must be a whole number of seconds (0 disables; positive values are clamped to min 60).")
        }
        if (heartbeat < 0) {
            return ToolJson.error("heartbeat must be a whole number of seconds (0 disables; positive values are clamped to min 60).")
        }

        // notify — asal jaisa: bool (exit par) ya list (pattern par).
        // Legacy args (notify_on_complete / watch_patterns) bhi chalenge.
        var notifyOnComplete = with(ToolJson) { args.bool("notify_on_complete") }
        var watchPatterns = parseStringList(args["watch_patterns"])
        when (val notifyEl = args["notify"]) {
            null -> { /* kuch nahi */ }
            else -> {
                val asBool = try {
                    notifyEl.jsonPrimitive.booleanOrNull
                } catch (e: Exception) {
                    null
                }
                if (asBool != null) {
                    notifyOnComplete = asBool
                    watchPatterns = emptyList()
                } else {
                    val asList = try {
                        notifyEl.jsonArray
                    } catch (e: Exception) {
                        null
                    }
                    if (asList != null) {
                        watchPatterns = asList.mapNotNull { el ->
                            try {
                                el.jsonPrimitive.contentOrNull?.takeIf { it.isNotBlank() }
                            } catch (e: Exception) {
                                null
                            }
                        }
                        notifyOnComplete = false
                    } else {
                        return ToolJson.error("notify must be true/false (notify on exit) or a list of strings (notify on output pattern match).")
                    }
                }
            }
        }

        var autoBackgroundNote: String? = null
        if (!background) {
            if (notifyOnComplete || watchPatterns.isNotEmpty()) {
                return ToolJson.error(
                    "notify only applies to background commands (foreground " +
                        "results return directly). Either drop it, or run as " +
                        "terminal(command=..., background=true, notify=...)."
                )
            }
            // Foreground heartbeat ka koi matlab nahi — asal bhi use
            // normalize karke hata deta hai (mana karne par model wahi
            // call baar-baar bhejta rehta tha).
            heartbeat = 0
            if (pty) {
                return ToolJson.error(
                    "pty requires background=true (a PTY session is interacted " +
                        "with via process(action='write'/'submit'), which needs a " +
                        "tracked background process). Retry as terminal(command=..., " +
                        "background=true, pty=true)."
                )
            }
            if (persistOnRelease) {
                return ToolJson.error(
                    "persist_on_release only applies to background commands (a foreground " +
                        "process is awaited inline and has nothing to persist). Retry as " +
                        "terminal(command=..., background=true, persist_on_release=true)."
                )
            }
            if (timeout > MAX_FOREGROUND_TIMEOUT_SECONDS) {
                // Asal vyavhaar: lamba foreground timeout background me
                // badal jata hai, notify ke saath.
                background = true
                notifyOnComplete = true
                autoBackgroundNote =
                    "Foreground timeout ${MAX_FOREGROUND_TIMEOUT_SECONDS}s se zyada tha — " +
                        "command background me chala diya gaya (notify_on_complete=true)."
            }
        }
        if (background && heartbeat > 0) {
            heartbeat = maxOf(heartbeat, ProcessRegistry.MIN_HEARTBEAT_SECONDS)
            notifyOnComplete = true // heartbeat delivery ke raaste par chalta hai
        }
        if (background && pty) {
            return ToolJson.error(
                "pty Android app me nahi hai — interactive CLI ke liye " +
                    "terminal(background=true) chalao aur process_manage " +
                    "(action='write'/'submit') se usse chalao."
            )
        }

        if (!isAvailable()) {
            return ToolJson.error("terminal: shell ($SHELL_PATH) is phone par nahi mila")
        }
        val workdir = if (workdirArg != null) {
            val resolved = FileSandbox.resolve(fileRoot, workdirArg)
                ?: return ToolJson.error("terminal: workdir sandbox ke bahar hai — sirf agent-files ke andar kaam hota hai")
            if (!resolved.exists() || !resolved.isDirectory) {
                return ToolJson.error("terminal: workdir '$workdirArg' nahi mila")
            }
            resolved
        } else {
            currentCwd()
        }

        return if (background) {
            startBackground(
                command = command,
                cwd = workdir,
                notifyOnComplete = notifyOnComplete,
                watchPatterns = watchPatterns,
                heartbeat = heartbeat,
                persistOnRelease = persistOnRelease,
                autoNote = autoBackgroundNote
            )
        } else {
            runForeground(command, workdir, timeout)
        }
    }

    // ------------------------------------------------------------------
    // Foreground
    // ------------------------------------------------------------------

    private suspend fun runForeground(
        command: String,
        cwd: File,
        timeoutSeconds: Int
    ): String = withContext(Dispatchers.IO) {
        val startedMs = System.currentTimeMillis()
        val process = try {
            buildProcess(command, cwd).start()
        } catch (e: Exception) {
            return@withContext ToolJson.error(
                "terminal: command chal nahi paya — ${e.message ?: e::class.simpleName}"
            )
        }
        // Output alag coroutine me padho — pipe bharne par process atak
        // na jaye (deadlock se bachao). 2 MB se zyada output chhodi jati hai.
        val reader = async(Dispatchers.IO) {
            val out = StringBuilder()
            var dropped = 0
            try {
                val streamReader = process.inputStream.bufferedReader(Charsets.UTF_8)
                val buffer = CharArray(READ_CHUNK_CHARS)
                while (true) {
                    val read = streamReader.read(buffer)
                    if (read <= 0) break
                    if (out.length < FOREGROUND_OUTPUT_KEEP_CHARS) {
                        out.append(buffer, 0, read)
                    } else {
                        dropped += read
                    }
                }
            } catch (ignored: Exception) {
            }
            out.toString() to dropped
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
            // Turn beech me roka gaya — process bhi maaro, cancellation
            // upar uthao (ToolRegistry use phir se uthata hai).
            try {
                process.destroyForcibly()
            } catch (ignored: Exception) {
            }
            reader.cancel()
            throw e
        }
        if (timedOut) {
            try {
                process.destroyForcibly()
            } catch (ignored: Exception) {
            }
            reader.cancel()
            return@withContext timedOutJson(timeoutSeconds, cwd)
        }
        val (output, _) = try {
            reader.await()
        } catch (e: Exception) {
            "" to 0
        }
        val (cwdAfter, cwdResetNote) = persistedCwdAfterRun()
        val durationMs = System.currentTimeMillis() - startedMs
        val runId = UUID.randomUUID().toString().replace("-", "").take(8)
        val (shownOutput, outputFileRel) = truncateOutput(output, runId)
        ToolJson.ok {
            put("output", shownOutput)
            put("exit_code", exitCode ?: -1)
            put("status", if (exitCode == 0) "completed" else "failed")
            put("cwd", cwdAfter.absolutePath)
            put("duration_ms", durationMs)
            if (exitCode != null && exitCode != 0) {
                put("error", "command exit code $exitCode se khatm hua")
            }
            if (outputFileRel != null) put("output_file", outputFileRel)
            val note = cwdResetNote
            if (note != null) put("note", note)
        }
    }

    /** Timeout wala natija — asal jaisa (exit_code 124 + saaf galti). */
    private fun timedOutJson(timeoutSeconds: Int, cwd: File): String {
        return ToolJson.ok {
            put("output", "")
            put("exit_code", 124)
            put("status", "timeout")
            put("cwd", cwd.absolutePath)
            put("error", "Command timed out after $timeoutSeconds seconds")
            put("note", "Timeout par process ko mara gaya (SIGKILL).")
        }
    }

    // ------------------------------------------------------------------
    // Background
    // ------------------------------------------------------------------

    private fun startBackground(
        command: String,
        cwd: File,
        notifyOnComplete: Boolean,
        watchPatterns: List<String>,
        heartbeat: Int,
        persistOnRelease: Boolean,
        autoNote: String?
    ): String {
        val process = try {
            buildProcess(command, cwd).start()
        } catch (e: Exception) {
            return ToolJson.error(
                "terminal: command chal nahi paya — ${e.message ?: e::class.simpleName}"
            )
        }
        val session = registry.register(
            process = process,
            command = command,
            notifyOnComplete = notifyOnComplete,
            watchPatterns = watchPatterns,
            heartbeatSeconds = heartbeat,
            persistOnRelease = persistOnRelease
        )
        return ToolJson.ok {
            put("output", "")
            put("exit_code", JsonNull)
            put("status", "started")
            put("session_id", session.id)
            session.pid?.let { put("pid", it) }
            put("notify_on_complete", notifyOnComplete)
            put("cwd", cwd.absolutePath)
            val note = buildString {
                if (autoNote != null) append(autoNote).append(' ')
                append("Background me chal raha hai — halat ke liye ")
                append("process_manage(action='poll', session_id='${session.id}') chalao; ")
                if (notifyOnComplete) {
                    append("khatm hone par notification milega.")
                } else {
                    append("khatm hone par notification NAHI milega (notify=true nahi tha).")
                }
                if (watchPatterns.isNotEmpty()) {
                    append(" Watch patterns: ${watchPatterns.joinToString()}.")
                }
            }
            put("note", note)
        }
    }

    // ------------------------------------------------------------------
    // Driver + haalat
    // ------------------------------------------------------------------

    /**
     * Driver script — `sh -c <driver> <command> <envFile> <cwd> <root> <cwdFile>`.
     * `$0` = command, `$1` = env file, `$2` = cwd, `$3` = sandbox root,
     * `$4` = cwd file. (Kotlin raw string me `$` ke baad sirf digit/? hai —
     * woh literal rehta hai, template nahi banta.)
     *
     * - Pehle pichli env file source hoti hai (`export` bachta hai).
     * - Phir cwd (ya root) par `cd`, phir command `eval` se.
     * - EXIT trap par `pwd` + `export -p` wapas likhe jate hain — `exit`
     *   ya `exec` wale command par trap nahi chalta, us haal me cwd/env
     *   nahi bachta (saaf likha hai, description me bhi).
     */
    private fun buildProcess(command: String, cwd: File): ProcessBuilder {
        try {
            stateDir.mkdirs()
        } catch (ignored: Exception) {
        }
        return ProcessBuilder(
            SHELL_PATH, "-c", DRIVER, command,
            envFile.absolutePath, cwd.absolutePath,
            fileRoot.absolutePath, cwdFile.absolutePath
        )
            .directory(fileRoot)
            .redirectErrorStream(true)
    }

    /** Abhi ka session cwd — likhi hui file se, sandbox ke andar ho toh. */
    private fun currentCwd(): File {
        val (cwd, _) = persistedCwdAfterRun()
        return cwd
    }

    /**
     * Cwd file padho + sandbox jaanch. Bahar ho toh root par wapas + note.
     * (Command `cd /` jaisi jagah gaya ho toh agli baar root se shuru.)
     */
    private fun persistedCwdAfterRun(): Pair<File, String?> {
        val saved = try {
            if (cwdFile.exists()) cwdFile.readText(Charsets.UTF_8).trim() else ""
        } catch (e: Exception) {
            ""
        }
        if (saved.isBlank()) return fileRoot to null
        val candidate = try {
            File(saved).canonicalFile
        } catch (e: Exception) {
            return fileRoot to null
        }
        val root = try {
            fileRoot.canonicalFile
        } catch (e: Exception) {
            fileRoot
        }
        val inside = candidate == root ||
            candidate.path.startsWith(root.path + File.separator)
        if (!inside || !candidate.exists() || !candidate.isDirectory) {
            try {
                cwdFile.writeText(root.absolutePath, Charsets.UTF_8)
            } catch (ignored: Exception) {
            }
            return root to
                "Command ne cwd ko sandbox se bahar le jaane ki koshish ki — " +
                "wapas agent-files root par lauta diya gaya."
        }
        return candidate to null
    }

    /**
     * Output katao — 100,000 chars se zyada ho toh aage 40k + peeche 60k,
     * beech me nishan. Poori output sandbox ke andar file me rehti hai.
     */
    private fun truncateOutput(output: String, runId: String): Pair<String, String?> {
        if (output.length <= MAX_OUTPUT_CHARS) return output to null
        val relPath = "${ProcessRegistry.OUTPUT_DIR_NAME}/term_$runId.txt"
        try {
            val outDir = File(fileRoot, ProcessRegistry.OUTPUT_DIR_NAME)
            outDir.mkdirs()
            File(outDir, "term_$runId.txt").writeText(output, Charsets.UTF_8)
        } catch (ignored: Exception) {
            return output.take(MAX_OUTPUT_CHARS) to null
        }
        val omitted = output.length - OUTPUT_HEAD_CHARS - OUTPUT_TAIL_CHARS
        val shown = output.take(OUTPUT_HEAD_CHARS) +
            "\n... [output kata gaya: $omitted chars chhode gaye; poora output $relPath me hai — read_file se padho] ...\n" +
            output.takeLast(OUTPUT_TAIL_CHARS)
        return shown to relPath
    }

    private fun parseStringList(element: kotlinx.serialization.json.JsonElement?): List<String> {
        if (element == null) return emptyList()
        val arr: JsonArray = try {
            element.jsonArray
        } catch (e: Exception) {
            return emptyList()
        }
        return arr.mapNotNull { el ->
            try {
                el.jsonPrimitive.contentOrNull?.takeIf { it.isNotBlank() }
            } catch (e: Exception) {
                null
            }
        }
    }

    companion object {
        /** Android ka shell. */
        const val SHELL_PATH: String = "/system/bin/sh"

        /** Terminal ki haalat ka folder — filesDir ke andar. */
        const val STATE_DIR_NAME: String = "terminal-state"

        /** Foreground timeout — default 180s, zyada se zyada 600s (asal). */
        const val DEFAULT_TIMEOUT_SECONDS: Int = 180
        const val MAX_FOREGROUND_TIMEOUT_SECONDS: Int = 600

        /** Output cap — asal `max_result_size_chars` (100,000). */
        const val MAX_OUTPUT_CHARS: Int = 100_000
        const val OUTPUT_HEAD_CHARS: Int = 40_000
        const val OUTPUT_TAIL_CHARS: Int = 60_000

        /** Foreground reader: itni output rakhne ke baad chhod do. */
        const val FOREGROUND_OUTPUT_KEEP_CHARS: Int = 2_000_000
        const val READ_CHUNK_CHARS: Int = 8192

        /**
         * Driver script — `sh -c <driver> <command> <envFile> <cwd> <root> <cwdFile>`.
         * `$0`=command, `$1`=env file, `$2`=cwd, `$3`=sandbox root, `$4`=cwd file.
         */
        const val DRIVER: String = """
            trap 'pwd > "$4" 2>/dev/null || true; export -p > "$1" 2>/dev/null || true' EXIT
            if [ -f "$1" ]; then . "$1" 2>/dev/null || true; fi
            cd "$2" 2>/dev/null || cd "$3" || exit 126
            eval "$0"
        """
    }
}
