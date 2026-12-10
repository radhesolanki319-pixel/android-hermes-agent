package com.hermes.agent.tools.environments

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Modal cloud execution environment — asal `tools/environments/modal.py`
 * (`ModalEnvironment`) ka Android roop. PARITY_LIST §6c, line 231.
 *
 * Asal niyam (yaha bhi):
 * - Spawn-per-call: har execute() sandbox me ek taaza `bash -c` chalata hai.
 * - Persistent mode: cleanup par filesystem snapshot banta hai (`modal_snapshots.json`
 *   me `direct:<task_id>` key se) aur agla session usi se restore hota hai; legacy
 *   bare-task-id key bhi padhi jati hai aur seedhi key me badal di jati hai.
 * - File sync: `FileSyncManager` remote `/root/.hermes` se jodta hai (single upload
 *   base64-over-stdin, bulk upload ek gzipped tar-over-stdin — SDK ki 64 KB
 *   exec-arg limit se bachne ke liye).
 * - Stdin 1 MB chunks me stream hoti hai (legacy server path ki 2 MB cap ke andar).
 *
 * Android roop / transport seam:
 * - Modal ka Python SDK (`modal` package — `App.lookup` / `Sandbox.create` /
 *   `exec` / `snapshot_filesystem` / `terminate`, sab `asyncio`) Android par hai
 *   hi nahi — isliye saari SDK calls [ModalSdk]/[ModalSandbox]/[ModalProcess]
 *   ke peeche hain. Asal `_AsyncWorker` (background thread + event loop) ka yaha
 *   koi roop nahi: seam synchronous hai; asal Modal JVM client aane par wahi
 *   seam implement karega. Command/image/snapshot/sync logic seam se independent
 *   hai aur oracle se asal Python ke khilaf jaancha gaya hai.
 * - Koi credential code me nahi: Modal token SDK/seam ke paas rehta hai.
 */

/** Modal snapshot store — asal `_snapshot_store()` (`<home>/modal_snapshots.json`). */
fun modalSnapshotStoreFile(hermesHome: File?): File =
    File(hermesHome ?: defaultHermesHome(), "modal_snapshots.json")

fun loadModalSnapshots(hermesHome: File?): Map<String, String> {
    val data = loadJsonStore(modalSnapshotStoreFile(hermesHome))
    val out = mutableMapOf<String, String>()
    for ((k, v) in data) {
        val s = (v as? JsonPrimitive)?.contentOrNull
        if (s != null) out[k] = s
    }
    return out
}

fun saveModalSnapshots(hermesHome: File?, data: Map<String, String>) {
    saveJsonStore(modalSnapshotStoreFile(hermesHome), data.mapValues { JsonPrimitive(it.value) })
}

/**
 * Snapshot restore candidate — asal `_get_snapshot_restore_candidate()`.
 * Namespaced `direct:<task_id>` key jeetti hai, legacy bare task-id key baad me.
 * Returns (snapshot_id, from_legacy_key).
 */
fun modalSnapshotRestoreCandidate(hermesHome: File?, taskId: String): Pair<String?, Boolean> {
    val snapshots = loadModalSnapshots(hermesHome)
    for ((key, legacy) in listOf("direct:$taskId" to false, taskId to true)) {
        val id = snapshots[key]
        if (!id.isNullOrEmpty()) return id to legacy
    }
    return null to false
}

/** Asal `_store_direct_snapshot()`: seedhi key likho, legacy key hatao. */
fun storeDirectModalSnapshot(hermesHome: File?, taskId: String, snapshotId: String) {
    val snapshots = loadModalSnapshots(hermesHome).toMutableMap()
    snapshots["direct:$taskId"] = snapshotId
    snapshots.remove(taskId)
    saveModalSnapshots(hermesHome, snapshots)
}

/** Asal `_delete_direct_snapshot()`: sirf wahi keys hatao jo snapshot se milti hain. */
fun deleteDirectModalSnapshot(hermesHome: File?, taskId: String, snapshotId: String? = null) {
    val snapshots = loadModalSnapshots(hermesHome).toMutableMap()
    val stale = listOf("direct:$taskId", taskId)
        .filter { snapshots[it] != null && (snapshotId == null || snapshotId == snapshots[it]) }
    for (key in stale) snapshots.remove(key)
    if (stale.isNotEmpty()) saveModalSnapshots(hermesHome, snapshots)
}

/**
 * Modal image ka Android roop — SDK `Image` object ki jagah spec.
 * `Registry` = registry reference + setup commands; `ImageId` = `im-...` snapshot
 * image; `Passthrough` = pehle se bana object (seam use karega).
 */
sealed class ModalImageSpec {
    data class Registry(val image: String, val setupCommands: List<String>) : ModalImageSpec()
    data class ImageId(val id: String) : ModalImageSpec()
    data class Passthrough(val value: Any?) : ModalImageSpec()
}

/**
 * Asal `_resolve_modal_image()`: registry images ko pip repair milta hai
 * (ensurepip) aur ubuntu/debian ko python3 bhi; `im-...` seedha image id hai.
 */
fun resolveModalImageSpec(imageSpec: Any?): ModalImageSpec {
    if (imageSpec !is String) return ModalImageSpec.Passthrough(imageSpec)
    if (imageSpec.startsWith("im-")) return ModalImageSpec.ImageId(imageSpec)
    val setupCommands = mutableListOf(
        "RUN rm -rf /usr/local/lib/python*/site-packages/pip* 2>/dev/null; " +
            "python -m ensurepip --upgrade --default-pip 2>/dev/null || true",
    )
    if ("ubuntu" in imageSpec.lowercase() || "debian" in imageSpec.lowercase()) {
        setupCommands.add(
            0,
            "RUN apt-get update -qq && apt-get install -y -qq python3 python3-venv > /dev/null 2>&1 || true",
        )
    }
    return ModalImageSpec.Registry(imageSpec, setupCommands)
}

/** Modal SDK process — `sandbox.exec.aio(...)` ka sync roop. */
interface ModalProcess {
    fun writeStdin(data: ByteArray)
    fun drainStdin()
    fun writeStdinEof()
    fun readStdout(): ByteArray?
    fun readStderr(): ByteArray?
    fun waitForExit(): Int
}

/** Modal sandbox — `Sandbox.create.aio("sleep", "infinity", ...)` se bana. */
interface ModalSandbox {
    fun exec(argv: List<String>, timeoutSeconds: Int? = null): ModalProcess
    fun snapshotFilesystem(): String?
    fun terminate()
}

/** Modal SDK ka seam — `App.lookup("hermes-agent")` + `Sandbox.create(...)`. */
interface ModalSdk {
    fun createSandbox(
        image: ModalImageSpec,
        appName: String,
        timeoutSeconds: Int,
        extraKwargs: Map<String, Any?>,
    ): ModalSandbox
}

/** Ustar tar + gzip banao (regular files, sorted order) — Python `tarfile "w:gz"` jaisa stream. */
fun buildTarGzBytes(staged: List<Pair<File, String>>): ByteArray {
    val tarOut = ByteArrayOutputStream()
    for ((file, arcName) in staged.sortedBy { it.second }) {
        val data = file.readBytes()
        tarOut.write(modalTarHeader(arcName, data.size.toLong()))
        tarOut.write(data)
        val pad = ((512 - (data.size % 512)) % 512)
        if (pad > 0) tarOut.write(ByteArray(pad))
    }
    tarOut.write(ByteArray(1024)) // do zero blocks = end-of-archive
    val gzOut = ByteArrayOutputStream()
    GZIPOutputStream(gzOut).use { it.write(tarOut.toByteArray()) }
    return gzOut.toByteArray()
}

private fun modalTarHeader(name: String, size: Long): ByteArray {
    val header = ByteArray(512)
    val nameBytes = name.toByteArray(Charsets.UTF_8)
    nameBytes.copyInto(header, 0, 0, minOf(nameBytes.size, 100))
    "0000644\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 100)
    "0000000\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 108)
    "0000000\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 116)
    val sizeOctal = "%011o\u0000".format(size).toByteArray(Charsets.UTF_8)
    sizeOctal.copyInto(header, 124)
    "00000000000\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 136)
    for (i in 148 until 156) header[i] = ' '.code.toByte()
    header[156] = '0'.code.toByte()
    "ustar\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 257)
    "00".toByteArray(Charsets.UTF_8).copyInto(header, 263)
    var sum = 0
    for (b in header) sum += b.toInt() and 0xFF
    "%06o\u0000 ".format(sum).toByteArray(Charsets.UTF_8).copyInto(header, 148)
    return header
}

/**
 * Modal cloud sandbox execution backend.
 *
 * Constructor turant sandbox banata hai (asal `__init__` jaisa): snapshot restore
 * candidate dekho, sandbox banao (restore fail ho toh base image se dobara), files
 * sync karo, session init karo.
 */
class ModalEnvironment(
    image: String,
    cwd: String = "/root",
    timeout: Int = 60,
    modalSandboxKwargs: Map<String, Any?>? = null,
    persistentFilesystem: Boolean = true,
    taskId: String = "default",
    val sdk: ModalSdk,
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
    override val snapshotTimeout: Int = 60

    private val persistent = persistentFilesystem
    private val taskIdValue = taskId
    private val sandboxKwargs: Map<String, Any?> = (modalSandboxKwargs ?: emptyMap()).toMap()
    private var sandbox: ModalSandbox? = null
    private var syncManager: FileSyncManager? = null

    companion object {
        /** Modal SDK stdin buffer limit — legacy server path 2 MB cap ke andar. */
        const val STDIN_CHUNK_SIZE: Int = 1 * 1024 * 1024
    }

    init {
        val (restoredId, restoredFromLegacy) =
            if (persistent) modalSnapshotRestoreCandidate(hermesHome, taskId) else null to false
        var created: ModalSandbox? = null
        var firstSucceeded = false
        try {
            created = createSandbox(restoredId ?: image)
            firstSucceeded = true
        } catch (e: Exception) {
            if (restoredId == null) throw e
            deleteDirectModalSnapshot(hermesHome, taskId, restoredId)
            created = createSandbox(image)
        }
        if (firstSucceeded && restoredId != null && restoredFromLegacy) {
            storeDirectModalSnapshot(hermesHome, taskId, restoredId)
        }
        sandbox = created
        syncManager = FileSyncManager(
            getFilesFn = { iterSyncFiles("/root/.hermes") },
            uploadFn = { hostPath, remotePath -> modalUpload(hostPath, remotePath) },
            deleteFn = { remotePaths -> modalDelete(remotePaths) },
            bulkUploadFn = { files -> modalBulkUpload(files) },
            bulkDownloadFn = { dest -> modalBulkDownload(dest) },
            hermesHome = hermesHome,
        )
        syncManager?.sync(force = true)
        initSession()
    }

    private fun requireSandbox(): ModalSandbox =
        sandbox ?: throw RuntimeException("Modal sandbox is not attached")

    private fun createSandbox(imageSpec: Any?): ModalSandbox {
        val kwargs = sandboxKwargs.toMutableMap()
        val rawTimeout = kwargs.remove("timeout")
        val createTimeout = when (rawTimeout) {
            is Number -> rawTimeout.toInt()
            is String -> rawTimeout.toIntOrNull() ?: 3600
            else -> 3600
        }
        return sdk.createSandbox(resolveModalImageSpec(imageSpec), "hermes-agent", createTimeout, kwargs)
    }

    /**
     * Asal `_exec()`: `bash -c cmd` sandbox me; stdin chunks me; `capture` par stdout
     * lauta; `failLabel` par non-zero exit RuntimeError banta hai (capture na ho toh
     * stderr detail ke saath).
     */
    fun execModal(
        cmd: String,
        timeout: Int,
        stdin: String? = null,
        failLabel: String? = null,
        capture: Boolean = false,
    ): ByteArray? {
        val proc = requireSandbox().exec(listOf("bash", "-c", cmd))
        if (stdin != null) streamModalStdin(proc, stdin)
        val data = if (capture) proc.readStdout() else null
        val exitCode = proc.waitForExit()
        if (failLabel != null && exitCode != 0) {
            // Python: f": {stderr_bytes}" — bytes ka repr aata hai (b'...'), decoded text nahi.
            val detail = if (capture) "" else ": ${pythonBytesRepr(proc.readStderr() ?: ByteArray(0))}"
            throw RuntimeException("Modal $failLabel failed (exit $exitCode)$detail")
        }
        return data
    }

    /**
     * Python `repr(bytes)` jaisa: `b'...'` (single quotes; agar content me `'` ho aur `"`
     * na ho toh double quotes). Escapes: `\\`, `\'`, `\n`, `\r`, `\t`, baaki
     * non-printable `\xNN`.
     */
    fun pythonBytesRepr(data: ByteArray): String {
        val useDouble = data.contains('\''.code.toByte()) && !data.contains('"'.code.toByte())
        val quote = if (useDouble) '"' else '\''
        val sb = StringBuilder("b").append(quote)
        for (b in data) {
            val v = b.toInt() and 0xFF
            when (v) {
                '\\'.code -> sb.append("\\\\")
                '\''.code -> if (useDouble) sb.append('\'') else sb.append("\\'")
                '"'.code -> if (useDouble) sb.append("\\\"") else sb.append('"')
                '\n'.code -> sb.append("\\n")
                '\r'.code -> sb.append("\\r")
                '\t'.code -> sb.append("\\t")
                in 0x20..0x7E -> sb.append(v.toChar())
                else -> sb.append("\\x%02x".format(v))
            }
        }
        return sb.append(quote).toString()
    }

    /** Asal `_stream_stdin()`: byte-exact UTF-8 payload, 1 MB chunks, phir EOF. */
    fun streamModalStdin(proc: ModalProcess, payload: String, chunkSize: Int = STDIN_CHUNK_SIZE) {
        // JVM me surrogateescape nahi hota — aam UTF-8 text byte-barabar hai.
        val data = payload.toByteArray(Charsets.UTF_8)
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + chunkSize, data.size)
            proc.writeStdin(data.copyOfRange(offset, end))
            proc.drainStdin()
            offset = end
        }
        proc.writeStdinEof()
        proc.drainStdin()
    }

    /** Ek file base64-over-stdin se upload karo. */
    fun modalUpload(hostPath: String, remotePath: String) {
        val parent = File(remotePath).parent ?: ""
        val cmd = "mkdir -p ${shellQuote(parent)} && base64 -d > ${shellQuote(remotePath)}"
        val payload = Base64.getEncoder().encodeToString(File(hostPath).readBytes())
        execModal(cmd, timeout = 30, stdin = payload)
    }

    /** Kai files ek in-memory gzipped tar-over-stdin se upload karo. */
    fun modalBulkUpload(files: List<Pair<String, String>>) {
        if (files.isEmpty()) return
        val staged = files.map { (hostPath, remotePath) -> File(hostPath) to remotePath.trimStart('/') }
        val payload = Base64.getEncoder().encodeToString(buildTarGzBytes(staged))
        val cmd = "${quotedMkdirCommand(uniqueParentDirs(files))} && base64 -d | tar xzf - -C /"
        execModal(cmd, timeout = 120, stdin = payload, failLabel = "bulk upload")
    }

    /** Remote .hermes/ ko tar archive ke roop me download karo. */
    fun modalBulkDownload(dest: File) {
        val data = execModal(
            "tar cf - --exclude='*.sock' -C / root/.hermes",
            timeout = 120,
            failLabel = "bulk download",
            capture = true,
        )
        if (data != null) dest.writeBytes(data)
    }

    fun modalDelete(remotePaths: List<String>) {
        execModal(quotedRmCommand(remotePaths), timeout = 15)
    }

    override fun beforeExecute() {
        syncManager?.sync() // rate-limited internally
    }

    override fun runBash(
        cmdString: String,
        login: Boolean,
        timeout: Int,
        stdinData: String?,
    ): EnvProcessHandle {
        val sb = requireSandbox()
        fun cancel() {
            try {
                sb.terminate()
            } catch (_: Exception) {
            }
        }
        fun execFn(): Pair<String, Int> {
            val proc = sb.exec(bashArgv(cmdString, login), timeoutSeconds = timeout)
            if (stdinData != null) streamModalStdin(proc, stdinData)
            val stdout = proc.readStdout()?.toString(Charsets.UTF_8) ?: ""
            val stderr = proc.readStderr()?.toString(Charsets.UTF_8) ?: ""
            val exitCode = proc.waitForExit()
            return listOf(stdout, stderr).filter { it.isNotEmpty() }.joinToString("\n") to exitCode
        }
        return ThreadedProcessHandle(::execFn, cancelFn = ::cancel)
    }

    /** Filesystem snapshot karo (agar persistent ho) phir sandbox band karo. */
    override fun cleanup() {
        val sb = sandbox ?: return
        syncManager?.syncBack()
        if (persistent) {
            // ttl=None: SDK default (30 din) idle snapshot expire kar deta; Hermes khud lifetime sambhalta hai.
            val snapshotId = try {
                sb.snapshotFilesystem()
            } catch (_: Exception) {
                null // snapshot errors non-fatal hain; sandbox phir bhi terminate hota hai
            }
            if (snapshotId != null) {
                try {
                    storeDirectModalSnapshot(hermesHome, taskIdValue, snapshotId)
                } catch (_: Exception) {
                }
            }
        }
        try {
            sb.terminate()
        } catch (_: Exception) {
        }
        sandbox = null
    }
}
