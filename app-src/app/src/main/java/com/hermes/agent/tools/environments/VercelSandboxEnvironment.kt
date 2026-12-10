package com.hermes.agent.tools.environments

import java.io.File
import kotlin.math.floor
import kotlinx.serialization.json.contentOrNull

/**
 * Vercel Sandbox execution environment — asal `tools/environments/vercel_sandbox.py`
 * (`VercelSandboxEnvironment`) ka Android roop. PARITY_LIST §6c, line 231.
 *
 * Asal niyam (yaha bhi):
 * - Persistence: task-scoped snapshot ids `vercel_sandbox_snapshots.json` me bachte
 *   hain; naya sandbox pehle snapshot se restore hota hai (3 retry, transient errors
 *   par), restore fail ho toh snapshot delete karke fresh sandbox banta hai.
 * - Create kwargs: timeout kam se kam 5 min; runtime+image ek saath nahi (runtime
 *   deprecated — set ho toh image drop, warning ke saath); resources sirf tab jab
 *   vcpus/memory me se ek bhi set ho; disk sirf 0 ya 51200 MB (warna ValueError).
 * - Wait-for-running: terminal states ABORTED/FAILED/STOPPED; timeout par dobara
 *   check karke terminal ya "did not reach running state" error.
 * - Ensure-ready: refresh fail ya terminal state ho toh recreate (client close +
 *   mark_recreated + fresh attach).
 * - Stdin staged file se (600 perms, dispatch ke baad user shell khud unlink karta
 *   hai); cancel par staged file khaali 600 file se overwrite hoti hai (sudo
 *   password jaisi cheez na bache) aur sandbox stop hota hai.
 * - `timeout` per-exec SDK me nahi hota — base `waitForProcess` cancel_fn se enforce
 *   karta hai; isliye `_run_bash` timeout ko ignore karta hai.
 *
 * Android roop / transport seam:
 * - Vercel Python SDK (`vercel.sandbox` — `Sandbox.create` / `run_command` /
 *   `write_files` / `download_file` / `snapshot` / `stop` / `client.close`)
 *   Android par hai hi nahi — isliye saari SDK calls [VercelSdk]/
 *   [VercelSandboxHandle] ke peeche hain. Retry/transient-check/snapshot/
 *   sync/staged-stdin logic seam se independent hai aur oracle se asal Python ke
 *   khilaf jaancha gaya hai. Vercel Sandbox REST API aane par wahi seam implement
 *   karega; token Settings/Keystore se aayega, code me koi key nahi.
 */

const val DEFAULT_VERCEL_CWD: String = "/vercel/sandbox"
const val DEFAULT_VERCEL_IMAGE: String = "vercel/sandbox/universal:latest"
const val DEFAULT_CONTAINER_DISK_MB: Int = 51200
const val VERCEL_CREATE_RETRY_ATTEMPTS: Int = 3
const val VERCEL_WRITE_RETRY_ATTEMPTS: Int = 3
val VERCEL_TRANSIENT_STATUS_CODES: Set<Int> = setOf(408, 425, 429, 500, 502, 503, 504)

enum class VercelSandboxStatus { RUNNING, PENDING, ABORTED, FAILED, STOPPED, UNKNOWN }

data class VercelResources(val vcpus: Int?, val memoryMb: Int?)

data class VercelCreateKwargs(
    val timeoutMs: Long,
    val runtime: String?,
    val image: String?,
    val resources: VercelResources?,
    val source: Map<String, Any?>? = null,
)

data class VercelCommandResult(
    val output: String?,
    val exitCode: Int?,
    val returncode: Int? = null,
)

data class VercelWriteFile(val path: String, val content: ByteArray, val mode: Int? = null)

/** SDK snapshot object ya raw dict se id nikaalne ke liye. */
data class VercelSnapshotIds(
    val snapshotId: String? = null,
    val snapshot_id: String? = null,
    val id: String? = null,
)

/** Vercel SDK error — status code / network flag / naam transient check ke liye. */
open class VercelSdkException(
    message: String,
    val statusCode: Int? = null,
    val isNetworkError: Boolean = false,
    val errorName: String? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** SDK `wait_for_status` ka timeout — asal `TimeoutError`. */
class VercelTimeoutException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Vercel sandbox — `Sandbox.create(...)` se bana. */
interface VercelSandboxHandle {
    val id: String
    val cwd: String
    val status: VercelSandboxStatus?
    fun refresh()
    fun waitForStatus(target: VercelSandboxStatus, timeoutMs: Long, pollIntervalMs: Long)
    fun runCommand(program: String, args: List<String>, cwd: String): VercelCommandResult
    fun writeFiles(files: List<VercelWriteFile>)
    fun downloadFile(remotePath: String, destPath: String)
    fun snapshot(): Any?
    fun stop(blocking: Boolean, timeoutMs: Long, pollIntervalMs: Long)
    fun closeClient()
}

/** Vercel SDK ka seam. */
interface VercelSdk {
    fun createSandbox(kwargs: VercelCreateKwargs): VercelSandboxHandle
}

/** Asal `_exception_chain()`: cause chain, cycle guard ke saath. */
fun vercelExceptionChain(exc: Throwable?): List<Throwable> {
    val chain = mutableListOf<Throwable>()
    val seen = mutableSetOf<Int>()
    var current = exc
    while (current != null && System.identityHashCode(current) !in seen) {
        chain.add(current)
        seen.add(System.identityHashCode(current))
        current = current.cause
    }
    return chain
}

/** Asal `_extract_status_code()`. */
fun extractVercelStatusCode(exc: Throwable): Int? {
    if (exc is VercelSdkException && exc.statusCode != null) return exc.statusCode
    return null
}

/**
 * Asal `_is_transient_vercel_error()`: chain me koi bhi transient status, network
 * error, ya `ratelimit`/`servererror` naam wala error ho toh true.
 */
fun isTransientVercelError(exc: Throwable): Boolean {
    val seen = mutableSetOf<Int>()
    var error: Throwable? = exc
    while (error != null && System.identityHashCode(error) !in seen) {
        seen.add(System.identityHashCode(error))
        val status = extractVercelStatusCode(error)
        val name = (if (error is VercelSdkException) error.errorName else null)
            ?: error::class.simpleName ?: ""
        if (status in VERCEL_TRANSIENT_STATUS_CODES ||
            (error is VercelSdkException && error.isNetworkError) ||
            "ratelimit" in name.lowercase() || "servererror" in name.lowercase()
        ) {
            return true
        }
        error = error.cause
    }
    return false
}

/** Asal `_retry_vercel_call()`: transient par `0.1 * attempt` seconds ruk kar retry. */
fun <T> retryVercelCall(
    label: String,
    attempts: Int,
    sleepFn: (Long) -> Unit,
    callback: () -> T,
): T {
    var attempt = 1
    while (true) {
        try {
            return callback()
        } catch (e: Exception) {
            if (attempt >= attempts || !isTransientVercelError(e)) throw e
            sleepFn(100L * attempt)
            attempt++
        }
    }
}

/**
 * Asal `_result_parts()`: (output, returncode) — raw strings aur purani shapes bhi
 * chalti hain; exit_code na ho toh returncode, dono na ho toh 1.
 */
fun vercelResultParts(result: VercelCommandResult?): Pair<String, Int> {
    if (result == null) return "" to 1
    val output = result.output ?: ""
    val exitCode = result.exitCode ?: result.returncode ?: 1
    return output to exitCode
}

/** Vercel snapshot store — asal `_snapshot_store()` (`<home>/vercel_sandbox_snapshots.json`). */
fun vercelSnapshotStoreFile(hermesHome: File?): File =
    File(hermesHome ?: defaultHermesHome(), "vercel_sandbox_snapshots.json")

fun loadVercelSnapshots(hermesHome: File?): Map<String, String> {
    val data = loadJsonStore(vercelSnapshotStoreFile(hermesHome))
    val out = mutableMapOf<String, String>()
    for ((k, v) in data) {
        val s = (v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        if (s != null) out[k] = s
    }
    return out
}

fun saveVercelSnapshots(hermesHome: File?, data: Map<String, String>) {
    saveJsonStore(
        vercelSnapshotStoreFile(hermesHome),
        data.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) },
    )
}

/** Asal `_store_snapshot()`: sirf non-empty task + snapshot id. */
fun storeVercelSnapshot(hermesHome: File?, taskId: String, snapshotId: String) {
    if (taskId.isNotEmpty() && snapshotId.isNotEmpty()) {
        val snapshots = loadVercelSnapshots(hermesHome).toMutableMap()
        snapshots[taskId] = snapshotId
        saveVercelSnapshots(hermesHome, snapshots)
    }
}

/** Asal `_delete_snapshot()`: sirf tab jab stored id wahi ho. */
fun deleteVercelSnapshot(hermesHome: File?, taskId: String, snapshotId: String) {
    val snapshots = loadVercelSnapshots(hermesHome).toMutableMap()
    if (taskId.isNotEmpty() && snapshots[taskId] == snapshotId) {
        snapshots.remove(taskId)
        saveVercelSnapshots(hermesHome, snapshots)
    }
}

/**
 * Asal `_extract_snapshot_id()`: SDK object ya raw dict; attribute pehle, phir dict
 * keys — har getter ke liye `snapshot_id`, `snapshotId`, `id` ke kram me.
 */
fun extractVercelSnapshotId(snapshot: Any?): String? {
    val getters = mutableListOf<(String) -> Any?>()
    if (snapshot is VercelSnapshotIds) {
        getters += { key ->
            when (key) {
                "snapshot_id" -> snapshot.snapshot_id
                "snapshotId" -> snapshot.snapshotId
                "id" -> snapshot.id
                else -> null
            }
        }
    }
    if (snapshot is Map<*, *>) {
        getters += { key -> snapshot[key] }
    }
    for (get in getters) {
        for (key in listOf("snapshot_id", "snapshotId", "id")) {
            val v = get(key)
            if (v is String && v.isNotEmpty()) return v
        }
    }
    return null
}

/** Asal `_is_terminal()`: ABORTED / FAILED / STOPPED. */
fun isVercelTerminalStatus(status: VercelSandboxStatus?): Boolean =
    status == VercelSandboxStatus.ABORTED ||
        status == VercelSandboxStatus.FAILED ||
        status == VercelSandboxStatus.STOPPED

/** Staged-stdin state machine — cancel() aur dispatch is par agree karte hain. */
private class VercelStdinState {
    var cancelled: Boolean = false
    var staged: String? = null
    var dispatched: Boolean = false
}

/**
 * Vercel cloud sandbox backend.
 *
 * Constructor turant sandbox attach karta hai (asal `__init__` jaisa): disk check,
 * create kwargs, fresh attach (restore ya create), files sync, session init.
 */
class VercelSandboxEnvironment(
    runtime: String? = null,
    cwd: String = DEFAULT_VERCEL_CWD,
    timeout: Int = 60,
    cpu: Double = 1.0,
    memory: Int = 5120,
    disk: Int = DEFAULT_CONTAINER_DISK_MB,
    persistentFilesystem: Boolean = true,
    taskId: String = "default",
    image: String? = null,
    val sdk: VercelSdk,
    hermesHome: File? = null,
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    passthroughPolicy: PassthroughPolicy = NoPassthroughPolicy,
    sudoSource: SudoPasswordSource = HeadlessSudoPasswordSource,
) : BaseEnvironment(
    cwd = cwd,
    timeout = timeout,
    hermesHome = hermesHome,
    passthroughPolicy = passthroughPolicy,
    sudoSource = sudoSource,
) {
    override val stdinMode: String = "payload"

    private val persistent = persistentFilesystem
    private val taskIdValue = taskId
    private val requestedCwdValue = cwd
    private val lock = Any()
    private var sandbox: VercelSandboxHandle? = null
    private var workspaceRoot: String = DEFAULT_VERCEL_CWD
    private var remoteHome: String = DEFAULT_VERCEL_CWD
    private var syncManager: FileSyncManager? = null
    private val createKwargs: VercelCreateKwargs

    init {
        if (disk != 0 && disk != DEFAULT_CONTAINER_DISK_MB) {
            throw IllegalArgumentException(
                "Vercel Sandbox does not support configurable container_disk. " +
                    "Use the default shared setting.",
            )
        }
        val vcpus = if (cpu > 0) floor(cpu).toInt() else null
        val memoryMb = if (memory > 0) memory else null
        // Vercel runtime+image ek saath reject karta hai; runtime deprecated hai, isliye
        // runtime set ho toh image drop hoti hai.
        createKwargs = VercelCreateKwargs(
            timeoutMs = maxOf(timeout * 1000L, 5 * 60 * 1000L),
            runtime = runtime,
            image = if (runtime != null) null else (image ?: DEFAULT_VERCEL_IMAGE),
            resources = if (vcpus != null || memoryMb != null) VercelResources(vcpus, memoryMb) else null,
        )
        attachFreshSandbox(cwd)
        syncManager?.sync(force = true)
        initSession()
    }

    private fun requireSandbox(): VercelSandboxHandle =
        sandbox ?: throw RuntimeException("Vercel sandbox is not attached")

    private fun remoteHermesDir(): String = "${remoteHome.trimEnd('/')}/.hermes"

    /** Asal `_create_sandbox()`: pehle snapshot restore (retry ke saath), phir fresh. */
    fun createSandbox(): VercelSandboxHandle {
        val snapshotId =
            if (persistent && taskIdValue.isNotEmpty()) loadVercelSnapshots(hermesHome)[taskIdValue] else null
        if (!snapshotId.isNullOrEmpty()) {
            try {
                val source = mapOf<String, Any?>("type" to "snapshot", "snapshot_id" to snapshotId)
                // Snapshot apna filesystem laata hai: runtime uske saath mana hai, aur
                // image us base ko describe karta jo snapshot pehle hi replace kar chuka.
                val restoreKwargs = createKwargs.copy(runtime = null, image = null, source = source)
                return retryVercelCall("sandbox restore", VERCEL_CREATE_RETRY_ATTEMPTS, sleepFn) {
                    sdk.createSandbox(restoreKwargs)
                }
            } catch (e: Exception) {
                deleteVercelSnapshot(hermesHome, taskIdValue, snapshotId)
            }
        }
        return retryVercelCall("sandbox create", VERCEL_CREATE_RETRY_ATTEMPTS, sleepFn) {
            sdk.createSandbox(createKwargs)
        }
    }

    /** Asal `_attach_fresh_sandbox()`: create, running ka intezaar, cwd/home + sync. */
    fun attachFreshSandbox(requestedCwd: String) {
        sandbox = createSandbox()
        waitForRunning()
        val sb = requireSandbox()
        workspaceRoot = if (sb.cwd.startsWith("/")) sb.cwd else DEFAULT_VERCEL_CWD
        remoteHome = detectRemoteHome()
        val containerBase = remoteHermesDir()
        syncManager = FileSyncManager(
            getFilesFn = { iterSyncFiles(containerBase) },
            uploadFn = { hostPath, remotePath -> vercelBulkUpload(listOf(hostPath to remotePath)) },
            deleteFn = { remotePaths -> vercelDelete(remotePaths) },
            bulkUploadFn = { files -> vercelBulkUpload(files) },
            bulkDownloadFn = { dest -> vercelBulkDownload(dest) },
            hermesHome = hermesHome,
        )
        cwd = when (requestedCwd) {
            "~" -> remoteHome
            "" -> workspaceRoot
            DEFAULT_VERCEL_CWD -> workspaceRoot
            else -> requestedCwd
        }
    }

    /** Asal `_detect_remote_home()`: `$HOME` puchho, `/` se shuru na ho toh workspace root. */
    fun detectRemoteHome(): String {
        return try {
            val result = requireSandbox().runCommand(
                "sh",
                listOf("-lc", "printf %s \"\$HOME\""),
                workspaceRoot,
            )
            val home = vercelResultParts(result).first.trim()
            if (home.startsWith("/")) home else workspaceRoot
        } catch (_: Exception) {
            workspaceRoot
        }
    }

    /** Asal `_wait_for_running()`. */
    fun waitForRunning(timeoutMs: Long = 30_000L) {
        val sb = requireSandbox()
        val running = VercelSandboxStatus.RUNNING
        val status = sb.status
        if (status == null || status == running) return
        if (isVercelTerminalStatus(status)) {
            throw RuntimeException("Sandbox entered terminal state: $status")
        }
        try {
            sb.waitForStatus(running, maxOf(timeoutMs, 1000L), 250L)
        } catch (e: VercelTimeoutException) {
            val now = sb.status
            if (isVercelTerminalStatus(now)) {
                throw RuntimeException("Sandbox entered terminal state: $now", e)
            }
            throw RuntimeException("Sandbox did not reach running state (last status: $now)", e)
        }
    }

    companion object {
        /** Asal `_close_sandbox_client()`: None sandbox no-op hai. */
        fun closeSandboxClient(sandbox: VercelSandboxHandle?) {
            try {
                sandbox?.closeClient()
            } catch (_: Exception) {
            }
        }

        /** Asal `_stop_sandbox()`: None sandbox no-op hai. */
        fun stopSandbox(sandbox: VercelSandboxHandle?) {
            try {
                sandbox?.stop(blocking = true, timeoutMs = 15_000L, pollIntervalMs = 500L)
            } catch (_: Exception) {
            }
        }
    }

    /** Asal `_snapshot_sandbox()`: persistent + task id ho toh snapshot store karo. */
    fun snapshotSandbox(sandbox: VercelSandboxHandle) {
        if (!persistent || taskIdValue.isEmpty()) return
        val snapshotId = try {
            extractVercelSnapshotId(sandbox.snapshot())
        } catch (_: Exception) {
            return
        }
        if (snapshotId.isNullOrEmpty()) return
        storeVercelSnapshot(hermesHome, taskIdValue, snapshotId)
    }

    /** Asal `_ensure_sandbox_ready()`: healthy reuse karo, warna recreate karo. */
    fun ensureSandboxReady() {
        val requestedCwd = cwd.ifEmpty { requestedCwdValue.ifEmpty { DEFAULT_VERCEL_CWD } }
        val sb = sandbox
        if (sb != null) {
            var refreshed = false
            try {
                sb.refresh()
                refreshed = true
            } catch (_: Exception) {
            }
            if (refreshed) {
                val status = sb.status
                if (!isVercelTerminalStatus(status)) {
                    waitForRunning()
                    return
                }
            }
            closeSandboxClient(sb)
            markRecreated()
        }
        attachFreshSandbox(requestedCwd)
    }

    /** Asal `_run_checked()`: script chalao, non-zero par RuntimeError. */
    fun runChecked(script: String, label: String) {
        val (output, returncode) = vercelResultParts(
            requireSandbox().runCommand("bash", listOf("-lc", script), workspaceRoot),
        )
        if (returncode != 0) throw RuntimeException("Vercel $label failed: ${output.trim()}")
    }

    /** Asal `_vercel_bulk_upload()`: `write_files` retry ke saath. */
    fun vercelBulkUpload(files: List<Pair<String, String>>) {
        if (files.isEmpty()) return
        val payload = files.map { (hostPath, remotePath) ->
            VercelWriteFile(remotePath, File(hostPath).readBytes())
        }
        val sb = requireSandbox()
        retryVercelCall("write_files", VERCEL_WRITE_RETRY_ATTEMPTS, sleepFn) {
            sb.writeFiles(payload)
        }
    }

    fun vercelDelete(remotePaths: List<String>) {
        if (remotePaths.isNotEmpty()) {
            runChecked(quotedRmCommand(remotePaths), "delete")
        }
    }

    /** Asal `_vercel_bulk_download()`: tar banao, download karo, remote tar hatao. */
    fun vercelBulkDownload(destTarPath: File) {
        val archiveMember = remoteHermesDir().trimStart('/')
        val remoteTar = "/tmp/.hermes_sync.${currentProcessId()}.tar"
        val sb = requireSandbox()
        try {
            runChecked(
                "tar cf ${shellQuote(remoteTar)} --exclude='*.sock' -C / ${shellQuote(archiveMember)}",
                "bulk download",
            )
            sb.downloadFile(remoteTar, destTarPath.absolutePath)
        } finally {
            try {
                sb.runCommand("bash", listOf("-lc", "rm -f ${shellQuote(remoteTar)}"), workspaceRoot)
            } catch (_: Exception) {
            }
        }
    }

    override fun beforeExecute() {
        synchronized(lock) {
            ensureSandboxReady()
            syncManager?.sync()
        }
    }

    override fun runBash(
        cmdString: String,
        login: Boolean,
        timeout: Int,
        stdinData: String?,
    ): EnvProcessHandle {
        // `timeout` jaan-bujh kar ignore: SDK me per-exec timeout nahi hai; base
        // `_wait_for_process` cancel_fn se enforce karta hai.
        @Suppress("UNUSED_PARAMETER")
        val unusedTimeout = timeout
        val sb = requireSandbox()
        val wsRoot = workspaceRoot
        val state = VercelStdinState()
        fun scrubStaged() { // caller holds `lock`
            val staged = state.staged
            if (staged != null && !state.dispatched) {
                // Staged par dispatch nahi hua: payload (sudo password ho sakta hai)
                // khaali 600 file se overwrite karke scrub karo.
                try {
                    sb.writeFiles(listOf(VercelWriteFile(staged, byteArrayOf(), 384)))
                } catch (_: Exception) {
                }
                state.staged = null
            }
        }
        fun cancel() {
            synchronized(lock) {
                state.cancelled = true
                scrubStaged()
                stopSandbox(sb)
            }
        }
        fun execFn(): Pair<String, Int> {
            var command = cmdString
            if (!stdinData.isNullOrEmpty()) { // khaali stdin == koi stdin nahi (base jaisa)
                synchronized(lock) {
                    if (state.cancelled) return "" to 130
                }
                val remoteStdin = stagedStdinPath()
                retryVercelCall("stdin upload", VERCEL_WRITE_RETRY_ATTEMPTS, sleepFn) {
                    sb.writeFiles(
                        listOf(
                            VercelWriteFile(
                                remoteStdin,
                                stdinData.toByteArray(Charsets.UTF_8),
                                384, // 0o600
                            ),
                        ),
                    )
                }
                command = BaseEnvironment.redirectStdinFromFile(cmdString, remoteStdin)
                synchronized(lock) { state.staged = remoteStdin }
            }
            synchronized(lock) {
                if (state.cancelled) {
                    // cancel() upload ke beech me chal sakta hai, `staged` set hone se pehle.
                    scrubStaged()
                    return "" to 130
                }
                state.dispatched = true
            }
            return vercelResultParts(
                sb.runCommand("bash", listOf(if (login) "-lc" else "-c", command), wsRoot),
            )
        }
        return ThreadedProcessHandle(::execFn, cancelFn = ::cancel)
    }

    override fun cleanup() {
        val sb: VercelSandboxHandle?
        val sm: FileSyncManager?
        synchronized(lock) {
            sb = sandbox
            sm = syncManager
            if (sb != null && sm != null) {
                try {
                    sm.syncBack()
                } catch (_: Exception) {
                }
            }
            sandbox = null
            syncManager = null
        }
        if (sb == null) return
        snapshotSandbox(sb)
        // Resource leak na ho — cleanup me sandbox hamesha stop hota hai (Modal/Daytona jaisa).
        stopSandbox(sb)
        closeSandboxClient(sb)
    }
}
