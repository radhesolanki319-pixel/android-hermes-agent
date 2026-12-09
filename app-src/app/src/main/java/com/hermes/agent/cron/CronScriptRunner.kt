package com.hermes.agent.cron

import com.hermes.agent.memory.EgressRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Cron ke saath script chalana — PARITY_LIST §10: "Cron ke saath
 * script chalana (`cron/scheduler_script.py`)".
 *
 * Asal roop: `cron/scheduler_script.py` ka `_run_job_script` (+
 * `_run_job_script_with_claim_heartbeat` ka heartbeat khayal).
 * Job ka `script` pre-run data-collection script hai: uska stdout
 * prompt me context block bankar judta hai; `no_agent=true` ho toh
 * script hi poora job hai (koi LLM nahi).
 *
 * Asal niyam (yaha bhi):
 * - Script sirf app ke `cron/scripts/` folder ke andar ho sakti hai
 *   (relative / absolute / `~` — sab validate hote hain; traversal /
 *   symlink escape / NUL byte block hote hain; file honi chahiye).
 * - Timeout default 3600s (asal `_DEFAULT_SCRIPT_TIMEOUT`); cancel /
 *   timeout par process tree rokne ki koshish hoti hai.
 * - stdout/stderr lossy decode; secrets output se redact hote hain
 *   (fail-closed — redactor fail ho toh kachcha text kabhi wapas nahi).
 * - Non-zero exit par "Script exited with code N" + stderr/stdout.
 * - Wake gate: aakhri non-empty line JSON `{"wakeAgent": false}` ho
 *   toh agent jagta hi nahi (silent run); khaali output par bhi
 *   agent call skip hoti hai (kuch report karne ko nahi).
 * - `workdir` sirf subprocess ka cwd hai; app process ka cwd kabhi
 *   nahi badalta.
 * - Claim heartbeat: one-shot job ka claim 300s TTL se pehle expire
 *   na ho, isliye lambi script chalte hue har 60s heartbeat milta
 *   hai (asal `_RUN_CLAIM_HEARTBEAT_SECONDS`).
 *
 * Android badlav (saaf likhe):
 * - `.sh` / `.bash` hi chalti hain — `/system/bin/sh` se (wahi
 *   shell jo `terminal` / `execute_code` chalata hai). `.py` ya koi
 *   aur extension par saaf galti: Python Android par hai hi nahi
 *   (shebang bhi nahi mana jata — asal ki tarah, chhota auditable
 *   surface). `interpreter` field bhi sirf shell ho sakta hai
 *   (absolute path, maujood + executable, naam sh/bash).
 * - Env minimal hai (PATH/HOME/TMPDIR) — app ke process env me koi
 *   secret hota hi nahi (keys Keystore me hain), isliye script ko
 *   koi key kabhi nahi milti.
 * - `workdir` app ke filesDir ke andar hona chahiye (sandbox —
 *   asal koi bhi absolute path deta hai; phone par app bahar likh
 *   hi nahi sakti).
 * - Process tree kill: JVM par process-group kill nahi hota — sirf
 *   direct child `destroyForcibly` hota hai; setsid karke bhaga hua
 *   grandchild bach sakta hai (jaani hui seema — asal ka
 *   `kill_process_tree` yaha nahi ban sakta).
 */
class CronScriptRunner(
    /** Asal HERMES_HOME/scripts/ ka Android roop — app me
     * `<profile>/cron/scripts/` (CronStore bhi `<profile>/cron/` me
     * hai; asal `<home>/scripts/` se yeh ek `cron/` segment alag hai,
     * kyunki app ka cron saara samaan ek jagah rakhta hai). */
    private val scriptsDir: File,
    /** App ka filesDir — `~` aur workdir validation ki jad. */
    private val appFilesDir: File,
    private val defaultTimeoutSeconds: Int = DEFAULT_SCRIPT_TIMEOUT_SECONDS
) {

    data class ScriptResult(val success: Boolean, val output: String)

    init {
        // Asal `_ensure_cron_dir` — folder na ho toh banao.
        try {
            scriptsDir.mkdirs()
        } catch (ignored: Exception) {
        }
    }

    /**
     * Job script ka path validate karo — `(path, null)` ya
     * `(null, error)`. Asal `_resolve_script_path` ka port.
     */
    fun resolveScriptPath(rawScriptPath: String): Pair<File?, String?> {
        val scriptsDirResolved = try {
            scriptsDir.canonicalFile
        } catch (e: Exception) {
            scriptsDir.absoluteFile
        }
        if ('\u0000' in rawScriptPath) {
            return Pair(
                null,
                "Blocked: script path contains a NUL byte: '$rawScriptPath'"
            )
        }
        val expanded: File = when {
            rawScriptPath == "~" -> appFilesDir
            rawScriptPath.startsWith("~/") ->
                File(appFilesDir, rawScriptPath.substring(2))
            rawScriptPath.startsWith("~") ->
                return Pair(
                    null,
                    "Blocked: script path is not a valid filesystem path: '$rawScriptPath'"
                )
            else -> File(rawScriptPath)
        }
        val path = try {
            if (expanded.isAbsolute) expanded.canonicalFile
            else File(scriptsDir, rawScriptPath).canonicalFile
        } catch (e: Exception) {
            return Pair(
                null,
                "Blocked: script path is not a valid filesystem path: '$rawScriptPath'"
            )
        }
        if (!path.path.startsWith(scriptsDirResolved.path + File.separator) &&
            path != scriptsDirResolved
        ) {
            return Pair(
                null,
                "Blocked: script path resolves outside the scripts directory " +
                    "($scriptsDirResolved): '$rawScriptPath'"
            )
        }
        if (!path.exists()) {
            return Pair(
                null,
                "Script not found: $path. Cron scripts are looked up only in this profile's folder " +
                    "($scriptsDirResolved); if the job was copied from another profile, copy the script " +
                    "there too, or edit the job."
            )
        }
        if (!path.isFile) {
            return Pair(null, "Script path is not a file: $path")
        }
        return Pair(path, null)
    }

    /**
     * `(argv, env_overlay, error)` — asal `_script_argv` ka Android
     * roop. Shebang nahi mana jata; extension se faisla hota hai.
     */
    fun scriptArgv(
        path: File,
        interpreter: String?
    ): Triple<List<String>?, Map<String, String>, String?> {
        val suffix = path.name.substringAfterLast('.', "").lowercase()
        if (suffix == "sh" || suffix == "bash") {
            val sh = when {
                File("/system/bin/sh").exists() -> "/system/bin/sh"
                else -> null
            } ?: return Triple(
                null, emptyMap(),
                "Cannot run .sh/.bash script '${path.name}': shell not found on this device."
            )
            return Triple(listOf(sh, path.path), emptyMap(), null)
        }
        if (!interpreter.isNullOrBlank()) {
            val (pythonExe, err) = resolveCronInterpreter(interpreter)
            if (pythonExe == null) return Triple(null, emptyMap(), err)
            return Triple(listOf(pythonExe, path.path), emptyMap(), null)
        }
        return Triple(
            null, emptyMap(),
            "Cannot run '${path.name}': Python Android par nahi hai — " +
                "script .sh/.bash me likho (interpreter se /system/bin/sh bhi chal sakta hai)."
        )
    }

    /**
     * Job ke `interpreter` field ki jaanch — asal
     * `_resolve_cron_interpreter` ka Android roop: absolute (ya `~`)
     * path, maujood + executable, naam shell jaisa (sh/bash/mksh).
     * Python wala asal dono naam jaanchta hai (diya hua + symlink
     * target) — yaha bhi dono jaanchte hain, isliye /system/bin/sh
     * (phone par mksh ki taraf symlink) bhi chalta hai. Python/
     * pythonw yaha mana hai — Python Android par hai hi nahi.
     */
    fun resolveCronInterpreter(interpreter: String): Pair<String?, String?> {
        val raw = interpreter.trim()
        val expanded: File = when {
            raw == "~" -> appFilesDir
            raw.startsWith("~/") -> File(appFilesDir, raw.substring(2))
            raw.startsWith("~") -> return Pair(
                null,
                "Unable to resolve interpreter path '$raw': '~user' yaha nahi chalta."
            )
            File(raw).isAbsolute -> File(raw)
            else -> return Pair(
                null,
                "Interpreter must be an absolute or ~-prefixed path (got '$raw'). " +
                    "Bare names like 'sh' are not stable across PATH changes."
            )
        }
        val resolved = try {
            expanded.canonicalFile
        } catch (e: Exception) {
            return Pair(null, "Unable to resolve interpreter path '$raw': ${e.message}")
        }
        if (!resolved.exists()) return Pair(null, "Interpreter not found: $raw")
        if (!resolved.isFile) return Pair(null, "Interpreter path is not a file: $resolved")
        if (!resolved.canExecute()) {
            return Pair(null, "Interpreter is not executable: $resolved")
        }
        // Asal Python dono naam jaanchta hai (diya hua + target) aur
        // DONO ko Python jaisa maangta hai — yaha bhi dono shell jaisi
        // honi chahiye: /system/bin/sh phone par mksh ki taraf symlink
        // hota hai, isliye mksh bhi shell hai. Koi ek naam bhi
        // shell jaisa na ho toh reject (jaise `sh` naam se python3).
        val names = setOf(expanded.name.lowercase(), resolved.name.lowercase())
        if (!names.all { it == "sh" || it == "bash" || it == "mksh" }) {
            return Pair(
                null,
                "Interpreter must be a shell (sh/bash/mksh) on Android: $resolved"
            )
        }
        return Pair(resolved.path, null)
    }

    /**
     * Cron job ki script chalao — `(success, output)`; fail par
     * output hi error message hai (agent ko report karne ke liye).
     * Asal `_run_job_script` ka port (blocking IO — Dispatchers.IO).
     */
    suspend fun runScript(
        scriptPath: String,
        workdir: String? = null,
        interpreter: String? = null,
        timeoutSeconds: Int = defaultTimeoutSeconds,
        heartbeat: (suspend () -> Unit)? = null
    ): ScriptResult = withContext(Dispatchers.IO) {
        val (path, pathErr) = resolveScriptPath(scriptPath)
        if (path == null) return@withContext ScriptResult(false, pathErr!!)
        val timeout = if (timeoutSeconds > 0) timeoutSeconds else DEFAULT_SCRIPT_TIMEOUT_SECONDS
        val (argv, envOverlay, argvErr) = try {
            scriptArgv(path, interpreter)
        } catch (e: Exception) {
            return@withContext ScriptResult(false, "Script execution failed: ${e.message}")
        }
        if (argv == null) return@withContext ScriptResult(false, argvErr!!)
        val workdirFile = resolveWorkdir(workdir)
            ?: return@withContext ScriptResult(
                false,
                "workdir must be an existing directory inside the app's files: '${workdir ?: ""}'"
            )
        val env = HashMap<String, String>()
        env["PATH"] = "/system/bin:/system/xbin"
        env["HOME"] = appFilesDir.path
        env["TMPDIR"] = File(appFilesDir, "cache").path
        env.putAll(envOverlay)
        val proc = try {
            val pb = ProcessBuilder(argv)
            pb.directory(workdirFile)
            pb.environment().clear()
            pb.environment().putAll(env)
            pb.start()
        } catch (e: Exception) {
            return@withContext ScriptResult(false, "Script execution failed: ${e.message}")
        }
        val stdoutBytes = ByteArrayOutputStream()
        val stderrBytes = ByteArrayOutputStream()
        val stdoutThread = Thread {
            try {
                proc.inputStream.copyTo(stdoutBytes)
            } catch (ignored: Exception) {
            }
        }.also { it.isDaemon = true; it.start() }
        val stderrThread = Thread {
            try {
                proc.errorStream.copyTo(stderrBytes)
            } catch (ignored: Exception) {
            }
        }.also { it.isDaemon = true; it.start() }
        val deadlineNanos = System.nanoTime() + timeout * 1_000_000_000L
        var lastHeartbeatNanos = System.nanoTime()
        try {
            while (true) {
                if (proc.waitFor(100, TimeUnit.MILLISECONDS)) break
                val now = System.nanoTime()
                if (heartbeat != null &&
                    now - lastHeartbeatNanos >= HEARTBEAT_NANOS
                ) {
                    try {
                        heartbeat()
                    } catch (ignored: Exception) {
                    }
                    lastHeartbeatNanos = now
                }
                if (now >= deadlineNanos) {
                    terminateProcess(proc)
                    drainPipes(proc, stdoutThread, stderrThread)
                    return@withContext ScriptResult(
                        false,
                        "Script timed out after ${timeout}s: $path"
                    )
                }
            }
        } catch (e: CancellationException) {
            terminateProcess(proc)
            drainPipes(proc, stdoutThread, stderrThread)
            throw e
        }
        drainPipes(proc, stdoutThread, stderrThread)
        val stdout = EgressRedaction.redactForEgress(
            String(stdoutBytes.toByteArray(), Charsets.UTF_8).trim()
        )
        val stderr = EgressRedaction.redactForEgress(
            String(stderrBytes.toByteArray(), Charsets.UTF_8).trim()
        )
        if (proc.exitValue() != 0) {
            val parts = ArrayList<String>()
            parts.add("Script exited with code ${proc.exitValue()}")
            if (stderr.isNotEmpty()) parts.add("stderr:\n$stderr")
            if (stdout.isNotEmpty()) parts.add("stdout:\n$stdout")
            return@withContext ScriptResult(false, parts.joinToString("\n"))
        }
        return@withContext ScriptResult(true, stdout)
    }

    /** `workdir` — subprocess ka cwd (default: scripts-dir ka parent). */
    private fun resolveWorkdir(workdir: String?): File? {
        if (workdir.isNullOrBlank()) return scriptsDir.parentFile ?: scriptsDir
        val expanded = when {
            workdir == "~" -> appFilesDir
            workdir.startsWith("~/") -> File(appFilesDir, workdir.substring(2))
            File(workdir).isAbsolute -> File(workdir)
            else -> File(appFilesDir, workdir)
        }
        return try {
            val canonical = expanded.canonicalFile
            val root = appFilesDir.canonicalFile
            if (!canonical.path.startsWith(root.path + File.separator) && canonical != root) {
                null
            } else if (!canonical.isDirectory) {
                null
            } else {
                canonical
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Process + uske bachcho ko rokne ki koshish (Android: direct child hi). */
    private fun terminateProcess(proc: Process) {
        try {
            proc.destroyForcibly()
        } catch (ignored: Exception) {
        }
    }

    /** Ruki hui process ki pipes band karke nikaalo (5s bound — asal `_drain_script_pipes`). */
    private fun drainPipes(proc: Process, vararg readers: Thread) {
        // PEHLE readers ko EOF tak khatm hone do — process khatm hone
        // par pipe band hoti hai aur copyTo khud rukta hai. Stream
        // pehle band karne se reader ka copyTo beech me kat jata tha
        // aur stdout/stderr ka output kho jata tha (oracle ne pakda:
        // exit-3 wale script ka stderr aur trim wale ka stdout gayab).
        for (reader in readers) {
            try {
                reader.join(5_000)
            } catch (ignored: Exception) {
            }
        }
        try {
            proc.waitFor(5, TimeUnit.SECONDS)
        } catch (ignored: Exception) {
        }
        // Bachha hua grandchild pipe khula rakhe toh bhi bounded raho:
        // stream band karo (reader unblock hota hai), phir dobara join.
        for (stream in listOf(proc.inputStream, proc.errorStream, proc.outputStream)) {
            try {
                stream.close()
            } catch (ignored: Exception) {
            }
        }
        for (reader in readers) {
            try {
                reader.join(1_000)
            } catch (ignored: Exception) {
            }
        }
    }

    companion object {
        /** Asal `_DEFAULT_SCRIPT_TIMEOUT` — 3600s (1 ghanta). */
        const val DEFAULT_SCRIPT_TIMEOUT_SECONDS = 3600

        /** Asal `_RUN_CLAIM_HEARTBEAT_SECONDS` — 60s. */
        const val HEARTBEAT_SECONDS = 60L
        private const val HEARTBEAT_NANOS = HEARTBEAT_SECONDS * 1_000_000_000L

        /** Pre-run script ka stdout — prompt me judne wala context block. */
        const val SCRIPT_OUTPUT_HEADING = "Script Output"
        const val SCRIPT_OUTPUT_INTRO =
            "The following data was collected by a pre-run script. " +
                "Use it as context for your analysis."
        const val SCRIPT_ERROR_HEADING = "Script Error"
        const val SCRIPT_ERROR_INTRO =
            "The data-collection script failed. Report this to the user."

        /**
         * Wake gate — asal `_parse_wake_gate`: False sirf tab jab
         * aakhri non-empty stdout line JSON `{"wakeAgent": false}` ho;
         * kuch aur (non-JSON, flag na ho, `wakeAgent: true`) ho toh
         * agent normal jagta hai. Asal `is not False` pehchan hai —
         * sirf ASLI JSON boolean false rokta hai; string "false" ya
         * number 0 nahi (isliye `isString` jaanch zaroori hai —
         * `booleanOrNull` string "false" ko bhi false bana deta hai).
         */
        fun parseWakeGate(scriptOutput: String): Boolean {
            val strippedLines = scriptOutput.split("\n").filter { it.isNotBlank() }
            if (strippedLines.isEmpty()) return true
            val gate = try {
                Json.Default.parseToJsonElement(strippedLines.last().trim()).jsonObject
            } catch (e: Exception) {
                return true
            }
            val wakeAgent = gate["wakeAgent"]?.let {
                if (it is JsonPrimitive && !it.isString) it.booleanOrNull else null
            }
            return wakeAgent != false
        }

        /** Prompt ke upar fenced data block — asal `_prepend_context_block`. */
        fun prependContextBlock(prompt: String, heading: String, intro: String, body: String): String {
            return "## $heading\n$intro\n\n```\n$body\n```\n\n$prompt"
        }
    }
}
