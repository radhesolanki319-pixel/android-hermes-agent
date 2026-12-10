package com.hermes.agent.tools.environments

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Sab Hermes execution environment backends ki base class.
 *
 * Asal roop: `tools/environments/base.py`.
 *
 * Unified spawn-per-call model: har command ek taaza `bash -c` process spawn
 * karta hai. Session snapshot (env vars, functions, aliases) init par ek baar
 * capture hota hai aur har command se pehle re-source hota hai. CWD in-band
 * stdout markers se persist karta hai.
 *
 * Android badlav:
 * - `run_bounded_sync` ki jagah ek daemon executor + Future timeout hai
 *   (wahi +2s grace).
 * - `kill_process_tree` /proc scan + `kill -9` se hai (Android Linux hai).
 * - `agent.deadline`, `tools.interrupt` ke dynamic imports injectable hain
 *   ([PassthroughPolicy], [SudoPasswordSource], [EnvironmentActivity]).
 * - `__del__` ki jagah [close] hai (best-effort cleanup).
 */

/** Extra seconds jo execute backstop inner wait deadline ke baad deta hai. */
const val EXECUTE_WAIT_BOUND_GRACE_SECONDS: Double = 2.0

/** Bade artifact ko slow exec channel se nikalne ka timeout (fetch_file). */
const val FETCH_TIMEOUT_SECONDS: Int = 300

/** HERMES_DEBUG_INTERRUPT=1 par interrupt/poll tracing on hoti hai. */
val DEBUG_INTERRUPT: Boolean = envVarEnabled("HERMES_DEBUG_INTERRUPT")

fun envVarEnabled(name: String, env: Map<String, String> = System.getenv()): Boolean {
    val value = env[name] ?: return false
    return value.trim().lowercase() in setOf("1", "true", "yes", "on")
}

/** Backend filesystem se file nikalne me fail hua. */
class FileFetchError(message: String) : RuntimeException(message)

/**
 * Terminal backend ki infrastructure/connection-class failure (SSH host down,
 * remote sync dead link par) — kabhi aisa command nahi jo sirf nonzero exit hua ho.
 */
class EnvironmentConnectionError(
    val reason: String,
    val retryHint: String = "This is an infrastructure failure, not a command failure. " +
        "Verify the backend is reachable (network, service running, " +
        "credentials), then retry the same command — recovery is " +
        "automatic once the backend is back.",
) : RuntimeException(reason)

/** Thread-local activity callback — lambi commands gateway ko zinda dikhati hain. */
object EnvironmentActivity {
    private val local = ThreadLocal<((String) -> Unit)?>()

    fun setCallback(cb: ((String) -> Unit)?) {
        local.set(cb)
    }

    fun getCallback(): ((String) -> Unit)? = local.get()

    fun captureCallback(): ((String) -> Unit)? = local.get()
}

/** Activity callback ka state (last_touch/start monotonic seconds). */
class ActivityState(
    var lastTouchMono: Double = System.nanoTime() / 1e9,
    var startMono: Double = System.nanoTime() / 1e9,
    var intervalSeconds: Double = 10.0,
)

/** Activity callback ko zyada se zyada har `interval` par fire karo. */
fun touchActivityIfDue(state: ActivityState, label: String) {
    val now = System.nanoTime() / 1e9
    if (now - state.lastTouchMono < state.intervalSeconds) return
    state.lastTouchMono = now
    try {
        EnvironmentActivity.getCallback()?.invoke("$label (${(now - state.startMono).toInt()}s elapsed)")
    } catch (_: Exception) {
    }
}

/** Host-side root — sab sandbox storage ke liye (`TERMINAL_SANDBOX_DIR` override). */
fun getSandboxDir(hermesHome: File?, envOverride: String? = null): File {
    val custom = envOverride ?: System.getenv("TERMINAL_SANDBOX_DIR")
    val dir = if (custom != null) File(custom) else File(hermesHome ?: defaultHermesHome(), "sandboxes")
    dir.mkdirs()
    return dir
}

fun defaultHermesHome(): File = File(System.getProperty("user.home") ?: ".", ".hermes")

/** Missing ya damaged snapshot store ko khaali samjho. */
fun loadJsonStore(path: File): Map<String, JsonElement> {
    return try {
        val text = path.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        val parsed = Json.parseToJsonElement(text)
        if (parsed is JsonObject) parsed.toMap() else emptyMap()
    } catch (_: Exception) {
        emptyMap()
    }
}

/** [data] ko pretty-printed JSON ke roop me [path] par likho. */
fun saveJsonStore(path: File, data: Map<String, JsonElement>) {
    path.parentFile?.mkdirs()
    val json = Json { prettyPrint = true }
    path.writeText(json.encodeToString(JsonObject.serializer(), JsonObject(data)), Charsets.UTF_8)
}

/** Cache comparison ke liye `(mtime, size)`, ya null jab unreadable ho. */
fun fileMtimeKey(hostPath: String): Pair<Double, Long>? {
    return try {
        val file = File(hostPath)
        if (!file.exists()) return null
        (file.lastModified() / 1000.0) to file.length()
    } catch (_: Exception) {
        null
    }
}

/** Python `repr(str)` jaisa (sirf error messages ke liye). */
fun pythonRepr(s: String): String = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

/** /proc scan se process tree ko kill karo (sabse gehre child se shuru). */
fun killProcessTree(pid: Long) {
    val descendants = mutableListOf<Long>()
    fun collect(parent: Long) {
        val childrenFile = File("/proc/$parent/task")
        val tasks = try {
            childrenFile.listFiles() ?: emptyArray()
        } catch (_: Exception) {
            emptyArray()
        }
        for (task in tasks) {
            val children = try {
                File(task, "children").readText().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            } catch (_: Exception) {
                emptyList()
            }
            for (child in children) {
                val childPid = child.toLongOrNull() ?: continue
                descendants.add(childPid)
                collect(childPid)
            }
        }
    }
    try {
        collect(pid)
    } catch (_: Exception) {
    }
    for (childPid in descendants.reversed()) {
        try {
            Runtime.getRuntime().exec(arrayOf("kill", "-9", childPid.toString())).waitFor()
        } catch (_: Exception) {
        }
    }
    try {
        Runtime.getRuntime().exec(arrayOf("kill", "-9", pid.toString())).waitFor()
    } catch (_: Exception) {
    }
}

/** Dynamic passthrough/secret-scope inputs — Android par app inhe bharta hai. */
interface PassthroughPolicy {
    fun getAllPassthrough(): Set<String>
    fun isMultiplexActive(): Boolean
    fun isGlobalEnv(name: String): Boolean
    fun resolvePassthroughValue(name: String, fallback: String?): String?
    fun additionalProfileScopedPassthroughNames(): Set<String>
    /** Process env jahan se passthrough values padhi jati hain (default: asal process env). */
    fun processEnv(): Map<String, String> = System.getenv()
}

/** Default: koi allowlist nahi, multiplex band — asal ke fail-soft defaults. */
object NoPassthroughPolicy : PassthroughPolicy {
    override fun getAllPassthrough(): Set<String> = emptySet()
    override fun isMultiplexActive(): Boolean = false
    override fun isGlobalEnv(name: String): Boolean = false
    override fun resolvePassthroughValue(name: String, fallback: String?): String? = fallback
    override fun additionalProfileScopedPassthroughNames(): Set<String> = emptySet()
}

/** Snapshot script ke quoting inputs (base.py `_snapshot_script_kwargs`). */
data class SnapshotScriptKwargs(
    val quotedCwd: String,
    val quotedSnap: String,
    val snapTmpTemplate: String,
    val cwdMarker: String,
)

/**
 * Is process me flight me foreground commands — host ke beech me exit karne
 * par poora tree orphan na ho, isliye process-exit funnel inhe maarta hai.
 */
object ForegroundRegistry {
    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private val liveForeground = mutableMapOf<Int, Pair<BaseEnvironment, EnvProcessHandle>>()
    private var exitFenced: Boolean = false
    private var spawnsInFlight: Int = 0
    private const val HARD_KILL_BUDGET_SECONDS: Double = 0.5

    fun enterForegroundSpawn(): Boolean {
        lock.withLock {
            if (exitFenced) return false
            spawnsInFlight++
            return true
        }
    }

    /** Spawn publish karo (null: spawn fail hua); true jab beech me exit fence upar aa gaya. */
    fun leaveForegroundSpawn(env: BaseEnvironment, spawned: EnvProcessHandle?): Boolean {
        lock.withLock {
            spawnsInFlight--
            if (spawned != null) {
                liveForeground[System.identityHashCode(spawned)] = env to spawned
            }
            cond.signalAll()
            return exitFenced
        }
    }

    fun removeForeground(spawned: EnvProcessHandle) {
        lock.withLock { liveForeground.remove(System.identityHashCode(spawned)) }
    }

    private fun quietKill(kill: (EnvProcessHandle) -> Unit, proc: EnvProcessHandle) {
        try {
            kill(proc)
        } catch (_: Exception) {
        }
    }

    /**
     * Flight me har foreground command ka process tree maaro; kitne signal hue woh lauta.
     * `now=true` wahi caller ke liye hai jo abhi `os._exit` karne wala hai.
     */
    fun killLiveForegroundProcesses(now: Boolean = false): Int {
        if (!now) {
            val live = lock.withLock { liveForeground.values.toList() }
            for ((env, proc) in live) quietKill({ p -> env.killProcess(p) }, proc)
            return live.size
        }
        val deadlineNanos = System.nanoTime() + (HARD_KILL_BUDGET_SECONDS * 1e9).toLong()
        exitFenced = true
        val live: List<Pair<BaseEnvironment, EnvProcessHandle>>
        lock.lock()
        try {
            // Spawns jo fence se pehle nikal gaye, unke register hone ka intezaar karo.
            while (spawnsInFlight != 0) {
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0) break
                try {
                    cond.await(remaining, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    break
                }
            }
            live = liveForeground.values.toList()
        } finally {
            lock.unlock()
        }
        val remote = mutableListOf<Thread>()
        for ((env, proc) in live) {
            if (proc is PopenProcessHandle) {
                quietKill({ p -> env.forceKillProcess(p) }, proc)
            } else {
                val t = Thread { quietKill({ p -> env.forceKillProcess(p) }, proc) }
                t.isDaemon = true
                remote.add(t)
                t.start()
            }
        }
        for (t in remote) {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining > 0) t.join(remaining / 1_000_000)
        }
        return live.size
    }
}

/**
 * Common interface aur unified execution flow — subclasses `_runBash()` aur
 * `cleanup()` implement karte hain; base `execute()` deta hai (snapshot sourcing,
 * CWD tracking, interrupt handling, timeout enforcement).
 */
abstract class BaseEnvironment(
    cwd: String,
    timeout: Int,
    env: Map<String, String> = emptyMap(),
    val hermesHome: File? = null,
    val passthroughPolicy: PassthroughPolicy = NoPassthroughPolicy,
    val sudoSource: SudoPasswordSource = HeadlessSudoPasswordSource,
) {
    var cwd: String = cwd
        protected set
    val timeout: Int = timeout
    val env: Map<String, String> = env

    val sessionId: String = UUID.randomUUID().toString().replace("-", "").substring(0, 12)
    val snapshotPath: String
    val cwdFile: String
    val cwdMarker: String
    var snapshotReady: Boolean = false
        protected set
    val snapshotPassthroughNames: MutableSet<String> = mutableSetOf()
    var preferNonlogin: Boolean = false
        protected set
    var recreatedNoticePending: Boolean = false
        private set

    /** Stdin execute() se _runBash tak kaise jata hai: "pipe" | "payload" | "heredoc". */
    open val stdinMode: String = "pipe"

    /** True sirf jab commands Hermes process ke SAME host par chalte hain. */
    open val isLocal: Boolean = false

    /** Snapshot creation timeout (slow cold-starts ke liye override). */
    open val snapshotTimeout: Int = 30

    /** Sirf jab timed-out probe apna command maar sakta hai bina backend tode. */
    open val sudoNopasswdProbeSupported: Boolean = false

    /** Local/Docker override karte hain (active profile scope se resolve). */
    open val profileScopedPassthrough: Boolean = false

    init {
        val tempDir = getTempDir().trimEnd('/').ifEmpty { "/" }
        snapshotPath = "$tempDir/hermes-snap-$sessionId.sh"
        cwdFile = "$tempDir/hermes-cwd-$sessionId.txt"
        cwdMarker = cwdMarker(sessionId)
    }

    open fun getTempDir(): String = "/tmp"

    /** Bash process spawn karo jo [cmdString] chalaye; har backend override karta hai. */
    abstract fun runBash(
        cmdString: String,
        login: Boolean = false,
        timeout: Int = 120,
        stdinData: String? = null,
    ): EnvProcessHandle

    /** Backend resources release karo (container, instance, connection). */
    abstract fun cleanup()

    // --- File extraction (backend -> host) ---

    /**
     * Backend filesystem se ek regular file host par nikalo. Ek hi transport har
     * backend ke liye: base64 exec channel ke upar, sandbox ke ANDAR bounded
     * (`head -c max+1`), unique markers se fenced.
     */
    fun fetchFile(remotePath: String, localDest: File, maxBytes: Int) {
        val marker = "__HERMES_FETCH_${UUID.randomUUID().toString().replace("-", "").substring(0, 12)}__"
        val quoted = shellQuote(remotePath)
        val result = execute(
            "[ -f $quoted ] && echo $marker && head -c ${maxBytes + 1} < $quoted | base64 && echo $marker",
            timeout = FETCH_TIMEOUT_SECONDS,
            rewriteCompoundBackground = false,
        )
        val output = (result["output"] as? String) ?: ""
        val first = output.indexOf(marker)
        val last = output.lastIndexOf(marker)
        if ((result["returncode"] as? Int ?: 0) != 0 || first == -1 || last <= first) {
            throw FileFetchError("could not read ${pythonRepr(remotePath)} in the sandbox (missing, not a regular file, or unreadable)")
        }
        val payload = output.substring(first + marker.length, last).split(Regex("\\s+")).joinToString("")
        val data: ByteArray = try {
            java.util.Base64.getDecoder().decode(payload)
        } catch (e: IllegalArgumentException) {
            throw FileFetchError("transfer of ${pythonRepr(remotePath)} was corrupted in transit: ${e.message}")
        }
        if (data.size > maxBytes) {
            throw FileFetchError("${pythonRepr(remotePath)} exceeds the ${maxBytes / (1024 * 1024)} MB delivery limit")
        }
        localDest.writeBytes(data)
    }

    /** Backend ke andar `readlink -f`, ya null jab resolve na ho. */
    fun fetchRealpath(remotePath: String): String? {
        val result = execute("readlink -f ${shellQuote(remotePath)} 2>/dev/null", rewriteCompoundBackground = false)
        if ((result["returncode"] as? Int ?: 0) != 0) return null
        val output = (result["output"] as? String) ?: ""
        return output.split("\n").reversed().firstOrNull { it.trim().startsWith("/") }?.trim()
    }

    // --- Session snapshot (initSession) ---

    open fun additionalProfileScopedPassthroughNames(): Iterable<String> = emptyList()

    fun snapshotExcludedPassthroughNames(): List<String> {
        if (!profileScopedPassthrough) return emptyList()
        try {
            if (passthroughPolicy.isMultiplexActive()) {
                val names = passthroughPolicy.getAllPassthrough() + additionalProfileScopedPassthroughNames()
                snapshotPassthroughNames.addAll(
                    names.filter { SHELL_ENV_NAME_RE.matches(it) },
                )
            }
        } catch (_: Exception) {
        }
        return snapshotPassthroughNames.sorted()
    }

    fun snapshotScriptKwargs(cwd: String): SnapshotScriptKwargs = SnapshotScriptKwargs(
        quotedCwd = quoteCwdForCd(cwd),
        quotedSnap = quoteShellPath(snapshotPath),
        snapTmpTemplate = quoteShellPath(snapshotPath + SNAP_TMP_SUFFIX),
        cwdMarker = cwdMarker,
    )

    /**
     * Login shell env ko snapshot file me capture karo (construction ke baad ek baar).
     * Success par `_snapshot_ready` set hota hai; fail hone par `bash -l` per command
     * fallback — jab tak non-login probe na bataye ki login bash hi dead hai.
     */
    fun initSession() {
        val bootstrap = snapshotBootstrapScript(
            excludedNames = snapshotExcludedPassthroughNames(),
            quotedCwd = snapshotScriptKwargs(cwd).quotedCwd,
            quotedSnap = snapshotScriptKwargs(cwd).quotedSnap,
            snapTmpTemplate = snapshotScriptKwargs(cwd).snapTmpTemplate,
            cwdMarker = cwdMarker,
        )
        try {
            val proc = runBash(bootstrap, login = true, timeout = snapshotTimeout)
            val result = waitForProcess(proc, timeout = snapshotTimeout)
            if ((result["returncode"] as? Int ?: 0) != 0) {
                throw RuntimeException("snapshot bootstrap failed with exit code ${result["returncode"]}")
            }
            snapshotReady = true
            updateCwd(result)
        } catch (e: Exception) {
            snapshotReady = false
            val (preferNonloginResult, _) = probeNonloginFallback(e.message ?: e.toString())
            preferNonlogin = preferNonloginResult
        }
    }

    fun probeNonloginFallback(detail: String): Pair<Boolean, String> {
        val probeTimeout = minOf(15, snapshotTimeout)
        return try {
            val probe = runBash("true", login = false, timeout = probeTimeout)
            val probeResult = waitForProcess(probe, timeout = probeTimeout)
            val prefer = (probeResult["returncode"] as? Int ?: 0) == 0
            if (!prefer) {
                val stdout = (probeResult["stdout"] as? String) ?: detail
                prefer to (stdout.trim().ifEmpty { detail })
            } else {
                prefer to detail
            }
        } catch (e: Exception) {
            false to "$detail; non-login probe: $e"
        }
    }

    // --- Command wrapping ---

    companion object {
        /**
         * `cd` target quote karo jabki `~` expansion bache (`~/...` `$HOME` se jata hai
         * taaki spaces wale suffix ek word rahein).
         */
        fun quoteCwdForCd(cwd: String): String {
            if (cwd == "~") return cwd
            if (cwd == "~/") return "\$HOME"
            if (cwd.startsWith("~/")) return "\$HOME/${shellQuote(cwd.substring(2))}"
            return shellQuote(cwd)
        }

        /** Heredoc se stdin_data ko poore command par redirect karo (SDK backends). */
        fun embedStdinHeredoc(command: String, stdinData: String, delimiter: String? = null): String {
            val delim = delimiter ?: "HERMES_STDIN_${UUID.randomUUID().toString().replace("-", "").substring(0, 12)}"
            return "{\n$command\n} << '$delim' < <(IFS= read -r -d '' s || :; printf '%s' \"\${s%?}\")\n" +
                "$stdinData\n$delim"
        }

        /** Shell ko staged [path] se stdin padhao aur command se pehle unlink karo. */
        fun redirectStdinFromFile(command: String, path: String): String {
            val quoted = shellQuote(path)
            return "exec 0< $quoted || exit \$?\nrm -f -- $quoted || exit \$?\n$command"
        }

        const val SUDO_PROBE_TIMEOUT_SECONDS: Int = 3
    }

    fun quoteShellPath(path: String): String = shellQuote(path)

    fun wrapCommand(command: String, cwd: String): String {
        val kwargs = snapshotScriptKwargs(cwd)
        return wrapCommandScript(
            command,
            quotedCwd = kwargs.quotedCwd,
            quotedSnap = kwargs.quotedSnap,
            snapTmpTemplate = kwargs.snapTmpTemplate,
            passthroughNames = snapshotExcludedPassthroughNames(),
            snapshotReady = snapshotReady,
            cwdMarker = kwargs.cwdMarker,
        )
    }

    fun stagedStdinPath(): String {
        val tempDir = getTempDir().trimEnd('/').ifEmpty { "/" }
        return "$tempDir/.hermes-stdin-${UUID.randomUUID().toString().replace("-", "")}"
    }

    // --- Process lifecycle ---

    /**
     * Poll-based wait — interrupt checking aur stdout draining ke saath (shared,
     * override nahi hota). Timeout par partial output + 124; interrupt par 130.
     */
    fun waitForProcess(
        proc: EnvProcessHandle,
        timeout: Int = 120,
        boundedCapture: Boolean = false,
        watchInterruptTid: Long? = null,
        output: BoundedOutputCollector? = null,
        yieldHandler: ((EnvProcessHandle, String) -> Map<String, Any?>?)? = null,
    ): MutableMap<String, Any?> {
        val collector = output ?: newOutputCollector(proc, boundedCapture, hermesHome = hermesHome)
        val drainStop = if (yieldHandler != null) AtomicBoolean(false) else null
        var drainThread = startDrainThread(proc, collector, drainStop)
        val nowMono = System.nanoTime() / 1e9
        val deadline = nowMono + timeout
        val activityState = ActivityState(lastTouchMono = nowMono, startMono = nowMono)
        val trace = WaitTrace(proc.pid, timeout, DEBUG_INTERRUPT, getActivityCallback = { EnvironmentActivity.getCallback() })
        trace.enter()

        fun killAndJoin() {
            killProcess(proc)
            drainThread.join(2000)
        }

        try {
            var pollSleepMs = 5L
            while (proc.poll() == null) {
                trace.iterations++
                if (InterruptState.isInterrupted() || InterruptState.isThreadInterrupted(watchInterruptTid)) {
                    trace.interrupted()
                    killAndJoin()
                    val result = finalizeWaitResult(
                        collector,
                        collector.render(suffix = "\n[Command interrupted]"),
                        130,
                    ).toMutableMap()
                    result["hermes_interrupted"] = true
                    return result
                }
                if (yieldHandler != null && InterruptState.consumeYield(watchInterruptTid)) {
                    drainStop?.set(true)
                    drainThread.join(1000)
                    val handed: Map<String, Any?>? = try {
                        yieldHandler(proc, collector.render())
                    } catch (_: Exception) {
                        null
                    }
                    if (handed != null) {
                        collector.closeSpill()
                        return handed.toMutableMap()
                    }
                    drainStop?.set(false)
                    drainThread = startDrainThread(proc, collector, drainStop)
                }
                if (System.nanoTime() / 1e9 > deadline) {
                    trace.timedOut()
                    killAndJoin()
                    var rendered = collector.render(suffix = "\n[Command timed out after ${timeout}s]")
                    if (collector.totalCharsValue == 0L) {
                        rendered = rendered.trimStart()
                    }
                    val result = finalizeWaitResult(collector, rendered, 124).toMutableMap()
                    result["hermes_timed_out"] = true
                    return result
                }
                touchActivityIfDue(activityState, "terminal command running")
                trace.heartbeat()
                Thread.sleep(pollSleepMs)
                if (pollSleepMs < 200) pollSleepMs = minOf((pollSleepMs * 1.5).toLong(), 200)
            }
        } catch (e: InterruptedException) {
            trace.exceptionExit()
            try {
                killAndJoin()
            } catch (_: Exception) {
            }
            Thread.currentThread().interrupt()
            throw e
        }

        drainThread.join(2000)
        try {
            proc.stdout?.close()
        } catch (_: Exception) {
        }
        trace.naturalExit(proc.returncode)

        val stdinThread = proc.stdinThread
        stdinThread?.join(5000)
        val rendered = collector.render()
        val result = finalizeWaitResult(collector, rendered, proc.returncode).toMutableMap()
        if (proc.stdinErrors.isNotEmpty()) {
            val err = proc.stdinErrors[0].toString()
            result["stdin_error"] = err
            result["output"] = rendered + "\n[stdin write failed: $err]"
        }
        return result
    }

    fun killProcess(proc: EnvProcessHandle) {
        try {
            proc.kill()
        } catch (_: Exception) {
        }
    }

    fun forceKillProcess(proc: EnvProcessHandle) {
        killProcess(proc)
    }

    // --- CWD extraction ---

    fun updateCwd(result: MutableMap<String, Any?>) {
        extractCwdFromOutput(result)
    }

    /**
     * `__HERMES_CWD_<session>__` marker ko `result["output"]` se parse karo, `cwd`
     * update karo aur marker line strip karo. `result["cwd"]` sirf tab set hota hai
     * jab IS command ne marker emit kiya ho.
     */
    fun extractCwdFromOutput(result: MutableMap<String, Any?>) {
        val output = (result["output"] as? String) ?: ""
        val split = splitCwdMarker(output, cwdMarker) ?: return
        val (cwdPath, cleaned) = split
        if (cwdPath != null) {
            cwd = cwdPath
            result["cwd_observed"] = true
            result["cwd"] = cwdPath
        }
        result["output"] = cleaned
    }

    // --- Hooks ---

    open fun beforeExecute() {}

    fun markRecreated() {
        recreatedNoticePending = true
    }

    // --- Unified execute() ---

    /**
     * Command chalao, `{"output", "returncode"}` lauta. `boundedCapture=true` sirf
     * foreground terminal tool set kar sakta hai — internal full-fidelity consumers
     * (file-op `cat` reads, RPC reads) ise False hi rakhte hain.
     *
     * `open` hai: Managed Modal (tool-gateway) `execute()` ko override karta hai,
     * jaise asal Python me — gateway command preparation/CWD/env-snapshot server
     * side karta hai, isliye base ka wrap/wait/snapshot machinery waha nahi chalta.
     */
    open fun execute(
        command: String,
        cwd: String = "",
        timeout: Int? = null,
        stdinData: String? = null,
        rewriteCompoundBackground: Boolean = true,
        boundedCapture: Boolean = false,
        yieldHandler: ((EnvProcessHandle, String) -> Map<String, Any?>?)? = null,
    ): MutableMap<String, Any?> {
        beforeExecute()

        val (preparedCommand, sudoStdin) = prepareCommand(command)
        var execCommand = preparedCommand ?: command
        if (rewriteCompoundBackground) {
            execCommand = rewriteCompoundBackground(execCommand)
        }
        val effectiveTimeout = if (timeout != null && timeout != 0) timeout else this.timeout
        val effectiveCwd = cwd.ifEmpty { this.cwd }

        var effectiveStdin: String? = if (sudoStdin != null) sudoStdin + (stdinData ?: "") else stdinData
        if (!effectiveStdin.isNullOrEmpty() && stdinMode == "heredoc") {
            execCommand = embedStdinHeredoc(execCommand, effectiveStdin!!)
            effectiveStdin = null
        }

        val wrapped = wrapCommand(execCommand, effectiveCwd)
        val login = !snapshotReady && !preferNonlogin

        val parentTid = Thread.currentThread().id
        val parentActivityCb = EnvironmentActivity.captureCallback()
        val procHolder = mutableListOf<EnvProcessHandle>()
        val outputHolder = mutableListOf<BoundedOutputCollector>()

        fun spawnAndWait(): Map<String, Any?> {
            if (parentActivityCb != null) EnvironmentActivity.setCallback(parentActivityCb)
            if (!ForegroundRegistry.enterForegroundSpawn()) {
                return mapOf("output" to "[host is exiting: command not started]", "returncode" to 130)
            }
            var spawned: EnvProcessHandle? = null
            val fenced: Boolean
            try {
                spawned = runBash(wrapped, login = login, timeout = effectiveTimeout, stdinData = effectiveStdin)
            } finally {
                fenced = ForegroundRegistry.leaveForegroundSpawn(this, spawned)
            }
            val proc = spawned ?: return mapOf("output" to "[host is exiting: command not started]", "returncode" to 130)
            procHolder.add(proc)
            if (fenced) {
                forceKillProcess(proc)
            }
            val output = newOutputCollector(proc, boundedCapture, hermesHome = hermesHome)
            outputHolder.add(output)
            try {
                return waitForProcess(
                    proc,
                    timeout = effectiveTimeout,
                    boundedCapture = boundedCapture,
                    watchInterruptTid = parentTid,
                    output = output,
                    yieldHandler = yieldHandler,
                )
            } finally {
                ForegroundRegistry.removeForeground(proc)
            }
        }

        fun onTimeout() {
            if (procHolder.isNotEmpty()) {
                killSpawnedTree(procHolder[0])
            }
        }

        val boundSeconds: Double = try {
            effectiveTimeout.toDouble()
        } catch (_: Exception) {
            120.0
        } + EXECUTE_WAIT_BOUND_GRACE_SECONDS

        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r).apply { isDaemon = true }
        }
        val future = executor.submit<Map<String, Any?>> { spawnAndWait() }
        val result: MutableMap<String, Any?>
        try {
            result = try {
                future.get((boundSeconds * 1000).toLong(), TimeUnit.MILLISECONDS).toMutableMap()
            } catch (e: java.util.concurrent.TimeoutException) {
                onTimeout()
                val suffix = "\n[Command timed out after ${effectiveTimeout}s]"
                val timedOut: MutableMap<String, Any?> = if (outputHolder.isNotEmpty()) {
                    val collector = outputHolder[0]
                    finalizeWaitResult(collector, collector.render(suffix = suffix).trimStart('\n'), 124).toMutableMap()
                } else {
                    mutableMapOf<String, Any?>("output" to suffix.trimStart('\n'), "returncode" to 124)
                }
                timedOut["hermes_timed_out"] = true
                timedOut
            } catch (e: java.util.concurrent.ExecutionException) {
                throw (e.cause ?: e)
            }
        } catch (e: InterruptedException) {
            onTimeout()
            Thread.currentThread().interrupt()
            throw e
        } finally {
            executor.shutdown()
        }
        updateCwd(result)
        if (recreatedNoticePending) {
            recreatedNoticePending = false
            result["environment_recreated"] = true
        }
        return result
    }

    fun killSpawnedTree(spawned: EnvProcessHandle) {
        try {
            killProcess(spawned)
        } catch (_: Exception) {
        }
        val pid = spawned.pid ?: return
        try {
            killProcessTree(pid)
        } catch (_: Exception) {
        }
    }

    // --- Shared helpers ---

    /** Best-effort cleanup (Python `__del__` ki jagah — app lifecycle se call karo). */
    fun close() {
        try {
            cleanup()
        } catch (_: Exception) {
        }
    }

    /**
     * Sudo ko piped password ke liye rewrite karo, ya waise hi chhodo jab backend
     * NOPASSWD ho. macOS `open` frontmost raise-ladder bhi lagata hai (Android par no-op).
     */
    fun prepareCommand(command: String): Pair<String?, String?> {
        val macos = transformMacosOpenCommand(command) ?: command
        return transformSudoCommand(
            macos,
            sudoNopasswdCheck = { sudoNopasswdWorks() },
            source = sudoSource,
        )
    }

    fun sudoNopasswdWorks(): Boolean {
        if (!sudoNopasswdProbeSupported) return false
        return try {
            val proc = runBash("sudo -n true", timeout = SUDO_PROBE_TIMEOUT_SECONDS)
            (waitForProcess(proc, timeout = SUDO_PROBE_TIMEOUT_SECONDS)["returncode"] as? Int ?: -1) == 0
        } catch (_: Exception) {
            false
        }
    }
}
