package com.hermes.agent.tools.environments

import java.io.File
import kotlin.math.ceil

/**
 * Daytona cloud execution environment — asal `tools/environments/daytona.py`
 * (`DaytonaEnvironment`) ka Android roop. PARITY_LIST §6c, line 231.
 *
 * Asal niyam (yaha bhi):
 * - Persistent mode: cleanup par sandbox STOP hota hai (filesystem bachta hai) aur
 *   agla session use resume karta hai — pehle naam se `get()`, phir legacy label
 *   wali `list()` (cursor-paginated iterator), aakhir me `create()`.
 * - Resources: MiB se GiB (`ceil`, kam se kam 1); disk 10 GB cap (warning ke saath).
 * - Home detection: sandbox me `echo $HOME`; cwd `~` ya `/home/daytona` ho toh home banta hai.
 * - Stdin staged file se jata hai (600 perms, dispatch ke baad user shell khud unlink
 *   karta hai); cancel hone par staged file scrub hoti hai aur sandbox stop hota hai.
 * - Shell timeout wrapper rehta hai (SDK timeout unreliable hai).
 *
 * Android roop / transport seam:
 * - Daytona Python SDK (`daytona` package) Android par hai hi nahi — isliye saari
 *   SDK calls [DaytonaClient]/[DaytonaSandbox] ke peeche hain. Command/resource/
 *   sync/staged-stdin logic seam se independent hai aur oracle se asal Python ke
 *   khilaf jaancha gaya hai. Daytona ka REST API (api.daytona.io) aane par wahi
 *   seam implement karega; token Settings/Keystore se aayega, code me koi key nahi.
 */

enum class DaytonaSandboxState { STARTED, STOPPED, ARCHIVED, CREATING, UNKNOWN }

data class DaytonaResources(val cpu: Int, val memoryGib: Int, val diskGib: Int)

data class DaytonaExecResult(val result: String, val exitCode: Int)

/** Daytona SDK sandbox — `process.exec` / `fs.*` / lifecycle. */
interface DaytonaSandbox {
    val id: String
    val state: DaytonaSandboxState
    fun start()
    fun stop()
    fun refreshData()
    fun exec(command: String, timeoutSeconds: Int?): DaytonaExecResult
    fun uploadFile(hostPath: String, remotePath: String)
    fun uploadBytes(content: ByteArray, remotePath: String)
    fun uploadFiles(files: List<Pair<String, String>>)
    fun downloadFile(remotePath: String, destPath: String)
    fun deleteFile(remotePath: String)
    fun setFilePermissions(remotePath: String, mode: String)
}

/** SDK `DaytonaError` — `get()` par not-found ka matlab yahi hota hai. */
class DaytonaError(message: String) : RuntimeException(message)

/** Daytona SDK client — `Daytona()`. */
interface DaytonaClient {
    fun get(name: String): DaytonaSandbox
    fun list(labels: Map<String, String>, limit: Int): List<DaytonaSandbox>
    fun create(
        image: String,
        name: String,
        labels: Map<String, String>,
        autoStopInterval: Int,
        resources: DaytonaResources,
    ): DaytonaSandbox
    fun delete(sandbox: DaytonaSandbox)
}

/** POSIX parent — `PurePosixPath(...).parent` jaisa (host Path kabhi nahi). */
fun posixParent(path: String): String {
    val idx = path.lastIndexOf('/')
    return when {
        idx < 0 -> "."
        idx == 0 -> "/"
        else -> path.substring(0, idx)
    }
}

/** Staged-stdin state machine — cancel() aur dispatch is par agree karte hain. */
private class DaytonaStdinState {
    var cancelled: Boolean = false
    var staged: String? = null
    var dispatched: Boolean = false
}

/**
 * Daytona cloud sandbox execution backend.
 *
 * Constructor turant sandbox banata/resume karta hai (asal `__init__` jaisa):
 * resume (get → legacy list) ya create, home detect, files sync, session init.
 */
class DaytonaEnvironment(
    image: String,
    cwd: String = "/home/daytona",
    timeout: Int = 60,
    cpu: Int = 1,
    memory: Int = 5120,
    disk: Int = 10240,
    persistentFilesystem: Boolean = true,
    taskId: String = "default",
    val client: DaytonaClient,
    hermesHome: File? = null,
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
    private val lock = Any()
    private var sandbox: DaytonaSandbox? = null
    private var remoteHome: String = "/root"
    private var syncManager: FileSyncManager? = null

    init {
        val memoryGib = maxOf(1, ceil(memory / 1024.0).toInt())
        var diskGib = maxOf(1, ceil(disk / 1024.0).toInt())
        if (diskGib > 10) diskGib = 10 // platform limit (asal warning deta hai)
        val resources = DaytonaResources(cpu = cpu, memoryGib = memoryGib, diskGib = diskGib)
        val labels = mapOf("hermes_task_id" to taskId)
        val sandboxName = "hermes-$taskId"
        var sb: DaytonaSandbox? = null
        if (persistent) {
            try {
                sb = client.get(sandboxName)
                sb.start()
            } catch (e: Exception) {
                // DaytonaError == not found: chup-chaap fall through; baaki warning ke saath
                sb = null
            }
            if (sb == null) {
                try {
                    sb = client.list(labels, 1).firstOrNull()
                    sb?.start()
                } catch (_: Exception) {
                    sb = null
                }
            }
        }
        if (sb == null) {
            sb = client.create(image, sandboxName, labels, 0, resources)
        }
        sandbox = sb
        var home = "/root"
        try {
            val detected = sb.exec("echo \$HOME", null).result.trim()
            if (detected.isNotEmpty()) {
                home = detected
                if (cwd == "~" || cwd == "/home/daytona") this.cwd = home
            }
        } catch (_: Exception) {
        }
        remoteHome = home
        syncManager = FileSyncManager(
            getFilesFn = { iterSyncFiles("$remoteHome/.hermes") },
            uploadFn = { hostPath, remotePath -> daytonaUpload(hostPath, remotePath) },
            deleteFn = { remotePaths -> daytonaDelete(remotePaths) },
            bulkUploadFn = { files -> daytonaBulkUpload(files) },
            bulkDownloadFn = { dest -> daytonaBulkDownload(dest) },
            hermesHome = hermesHome,
        )
        syncManager?.sync(force = true)
        initSession()
    }

    private fun requireSandbox(): DaytonaSandbox =
        sandbox ?: throw RuntimeException("Daytona sandbox is not attached")

    /** Ek file Daytona SDK se upload karo (pehle remote parent mkdir). */
    fun daytonaUpload(hostPath: String, remotePath: String) {
        val parent = posixParent(remotePath)
        requireSandbox().exec(quotedMkdirCommand(listOf(parent)), null)
        requireSandbox().uploadFile(hostPath, remotePath)
    }

    /** Kai files ek multipart POST se upload karo. */
    fun daytonaBulkUpload(files: List<Pair<String, String>>) {
        if (files.isEmpty()) return
        val parents = uniqueParentDirs(files)
        if (parents.isNotEmpty()) {
            requireSandbox().exec(quotedMkdirCommand(parents), null)
        }
        requireSandbox().uploadFiles(files)
    }

    /** Remote .hermes/ ko tar archive ke roop me download karo. */
    fun daytonaBulkDownload(dest: File) {
        val relBase = "$remoteHome/.hermes".trimStart('/')
        // PID-suffixed remote temp path — concurrent sync_back se collision nahi.
        val remoteTar = "/tmp/.hermes_sync.${currentProcessId()}.tar"
        requireSandbox().exec(
            "tar cf ${shellQuote(remoteTar)} --exclude='*.sock' -C / ${shellQuote(relBase)}",
            null,
        )
        requireSandbox().downloadFile(remoteTar, dest.absolutePath)
        try {
            requireSandbox().exec("rm -f ${shellQuote(remoteTar)}", null)
        } catch (_: Exception) {
        } // best-effort cleanup
    }

    fun daytonaDelete(remotePaths: List<String>) {
        requireSandbox().exec(quotedRmCommand(remotePaths), null)
    }

    /** Sandbox stop ho gaya ho (e.g. pehle interrupt se) toh restart karo. */
    fun ensureSandboxReady() {
        val sb = requireSandbox()
        sb.refreshData()
        if (sb.state == DaytonaSandboxState.STOPPED || sb.state == DaytonaSandboxState.ARCHIVED) {
            sb.start()
        }
    }

    override fun beforeExecute() {
        synchronized(lock) { ensureSandboxReady() }
        syncManager?.sync()
    }

    override fun runBash(
        cmdString: String,
        login: Boolean,
        timeout: Int,
        stdinData: String?,
    ): EnvProcessHandle {
        val sb = requireSandbox()
        val state = DaytonaStdinState()
        fun scrubStaged() { // caller holds `lock`
            val staged = state.staged
            if (staged != null && !state.dispatched) {
                // Uploaded par dispatch nahi hua: iske alawa koi unlink nahi karega.
                try {
                    sb.deleteFile(staged)
                } catch (_: Exception) {
                }
                state.staged = null
            }
        }
        fun cancel() {
            synchronized(lock) {
                state.cancelled = true
                scrubStaged()
                try {
                    sb.stop()
                } catch (_: Exception) {
                }
            }
        }
        fun execFn(): Pair<String, Int> {
            var command = cmdString
            if (!stdinData.isNullOrEmpty()) { // khaali stdin == koi stdin nahi (base jaisa)
                synchronized(lock) {
                    if (state.cancelled) return "" to 130
                }
                val remoteStdin = stagedStdinPath()
                sb.uploadBytes(stdinData.toByteArray(Charsets.UTF_8), remoteStdin)
                synchronized(lock) { state.staged = remoteStdin }
                sb.setFilePermissions(remoteStdin, "600")
                command = BaseEnvironment.redirectStdinFromFile(cmdString, remoteStdin)
            }
            val shellCmd = "bash ${if (login) "-l " else ""}-c ${shellQuote(command)}"
            synchronized(lock) {
                if (state.cancelled) {
                    // cancel() upload ke beech me chal sakta hai, `staged` set hone se pehle.
                    scrubStaged()
                    return "" to 130
                }
                state.dispatched = true
            }
            val response = sb.exec(shellCmd, timeout)
            return (response.result) to response.exitCode
        }
        return ThreadedProcessHandle(::execFn, cancelFn = ::cancel)
    }

    override fun cleanup() {
        synchronized(lock) {
            val sb = sandbox ?: return
            // sync_back lock ke andar aur None guard ke baad — pehle se cleaned env
            // dobara retry storm trigger nahi karta.
            syncManager?.let {
                try {
                    it.syncBack()
                } catch (_: Exception) {
                }
            }
            try {
                if (persistent) {
                    sb.stop()
                } else {
                    client.delete(sb)
                }
            } catch (_: Exception) {
            }
            sandbox = null
        }
    }
}
