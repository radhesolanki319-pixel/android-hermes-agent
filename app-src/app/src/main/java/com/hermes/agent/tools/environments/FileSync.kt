package com.hermes.agent.tools.environments

import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Remote execution backends ka shared file sync manager.
 *
 * Asal roop: `tools/environments/file_sync.py` (SSH, Modal, Daytona use karte hain;
 * Docker/Singularity bind mounts use karte hain, isliye inhe zaroorat nahi).
 *
 * Android badlav:
 * - `fcntl.flock` ki jagah `FileChannel.lock()` hai.
 * - `psutil.pid_exists` ki jagah /proc check hai.
 * - `tarfile` ki jagah chhota ustar reader hai ([extractTarFile] — `filter="data"`
 *   jaisa: sirf regular files/dirs, traversal-safe).
 * - SIGINT deferral Android par nahi hai (yaha koi SIGINT semantics nahi).
 * - Credential/skills/cache file enumeration injectable providers se aati hai
 *   (`tools/credential_files.py` Android par abhi nahi hai).
 */

const val SYNC_INTERVAL_SECONDS: Double = 5.0
const val FORCE_SYNC_ENV: String = "HERMES_FORCE_FILE_SYNC"

const val SYNC_BACK_MAX_RETRIES: Int = 3
val SYNC_BACK_BACKOFF_SECONDS: List<Long> = listOf(2, 4, 8)
const val SYNC_BACK_MAX_BYTES: Long = 2L * 1024 * 1024 * 1024 // 2 GiB
const val SYNC_BACK_MAX_BYTES_KEY: String = "sync_back_max_bytes"
const val SYNC_BACK_TEMP_PREFIX: String = "hermes-sync-back-"
const val SYNC_BACK_STALE_SECONDS: Long = 30 * 60

typealias UploadFn = (hostPath: String, remotePath: String) -> Unit
typealias BulkUploadFn = (files: List<Pair<String, String>>) -> Unit
typealias BulkDownloadFn = (destTarPath: File) -> Unit
typealias DeleteFn = (remotePaths: List<String>) -> Unit
typealias GetFilesFn = () -> List<Pair<String, String>>

/** Extraction cap; config.yaml `terminal.sync_back_max_bytes` override karta hai. */
fun syncBackMaxBytes(configMaxBytes: (() -> Int?)? = null): Long {
    val raw = try {
        configMaxBytes?.invoke()
    } catch (_: Exception) {
        null
    }
    return raw?.toLong() ?: SYNC_BACK_MAX_BYTES
}

fun syncBackTempPrefix(): String = "$SYNC_BACK_TEMP_PREFIX${currentProcessId()}-"

fun currentProcessId(): Long {
    return try {
        android.os.Process.myPid().toLong()
    } catch (_: Exception) {
        0L
    }
}

/** Kya sync-back temp entry banane wala process abhi bhi zinda ho sakta hai. */
fun tempEntryOwnerAlive(name: String): Boolean {
    val pidPart = name.substring(SYNC_BACK_TEMP_PREFIX.length).split("-", limit = 2)[0]
    if (pidPart.isEmpty() || !pidPart.all { it.isDigit() }) return true
    return File("/proc/$pidPart").exists()
}

/**
 * Hard-killed process ke chhode sync-back tars/staging dirs hatayo.
 * Sirf is module ke prefix wali entries: owner PID dead ho toh turant, warna
 * sirf `SYNC_BACK_STALE_SECONDS` se purani. Kitni hatayi woh lauta.
 */
fun cleanupStaleSyncBackTemp(tempDir: File? = null): Int {
    val directory = tempDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
    val cutoff = System.currentTimeMillis() - SYNC_BACK_STALE_SECONDS * 1000
    var removed = 0
    val candidates = try {
        directory.listFiles { f -> f.name.startsWith(SYNC_BACK_TEMP_PREFIX) } ?: emptyArray()
    } catch (_: Exception) {
        return 0
    }
    for (candidate in candidates) {
        try {
            if (Files.isSymbolicLink(candidate.toPath())) continue
            if (tempEntryOwnerAlive(candidate.name) && candidate.lastModified() >= cutoff) continue
            if (candidate.isDirectory) candidate.deleteRecursively() else candidate.delete()
            removed++
        } catch (_: Exception) {
        }
    }
    return removed
}

/** Host path ka canonical string form (`resolve()` na ho toh `expanduser()`). */
fun resolveHostPathStr(hostPath: String): String {
    return try {
        File(hostPath.replaceFirst("~", System.getProperty("user.home") ?: "~")).canonicalPath
    } catch (_: Exception) {
        File(hostPath.replaceFirst("~", System.getProperty("user.home") ?: "~")).absolutePath
    }
}

fun sha256File(path: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(path).use { input ->
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Remote paths ke batch ke liye shell `rm -f` command banao. */
fun quotedRmCommand(remotePaths: List<String>): String =
    "rm -f " + remotePaths.joinToString(" ") { shellQuote(it) }

/** Directories ke batch ke liye shell `mkdir -p` command banao. */
fun quotedMkdirCommand(dirs: List<String>): String =
    "mkdir -p " + dirs.joinToString(" ") { shellQuote(it) }

/** (host, remote) pairs se sorted unique parent directories nikalo. */
fun uniqueParentDirs(files: List<Pair<String, String>>): List<String> {
    val parents = mutableSetOf<String>()
    for ((_, remote) in files) {
        val idx = remote.lastIndexOf('/')
        parents.add(if (idx >= 0) remote.substring(0, idx) else "")
    }
    return parents.sorted()
}

/**
 * Remote par sync karne wale saare (host_path, remote_path) pairs enumerate karo.
 * Credential paths hardcoded /root/.hermes se [containerBase] par remap hote hain
 * (remote home alag ho sakta hai).
 */
fun iterSyncFiles(
    containerBase: String = "/root/.hermes",
    credentialMounts: () -> List<Map<String, String>> = { emptyList() },
    skillsFiles: (String) -> List<Map<String, String>> = { emptyList() },
    cacheFiles: (String) -> List<Map<String, String>> = { emptyList() },
): List<Pair<String, String>> {
    val files = mutableListOf<Pair<String, String>>()
    for (entry in credentialMounts()) {
        val host = entry["host_path"] ?: continue
        val container = entry["container_path"] ?: continue
        files.add(host to container.replaceFirst("/root/.hermes", containerBase))
    }
    for (entry in skillsFiles(containerBase) + cacheFiles(containerBase)) {
        val host = entry["host_path"] ?: continue
        val container = entry["container_path"] ?: continue
        files.add(host to container)
    }
    return files
}

/** InputStream se exactly [n] bytes skip karo (skip() kam bhi lauta sakta hai). */
private fun skipFully(input: FileInputStream, n: Long) {
    var remaining = n
    while (remaining > 0) {
        val skipped = input.skip(remaining)
        if (skipped <= 0) break
        remaining -= skipped
    }
}

/**
 * Minimal ustar tar reader — Python `tarfile.extractall(filter="data")` jaisa:
 * sirf regular files aur directories; absolute paths, `..` components aur
 * links (symlink/hardlink/device) skip hote hain.
 */
/** PAX extended-header data (`<len> <key>=<value>\n` records) se `path` nikaalo. */
fun parsePaxPath(data: ByteArray): String? {
    var i = 0
    while (i < data.size) {
        var sp = -1
        var j = i
        while (j < data.size) {
            if (data[j] == ' '.code.toByte()) {
                sp = j
                break
            }
            j++
        }
        if (sp == -1) break
        val len = String(data, i, sp - i, Charsets.UTF_8).trim().toIntOrNull() ?: break
        if (len <= 0 || i + len > data.size) break
        val record = String(data, sp + 1, i + len - sp - 1, Charsets.UTF_8).trimEnd('\n')
        val eq = record.indexOf('=')
        if (eq > 0 && record.substring(0, eq) == "path") return record.substring(eq + 1)
        i += len
    }
    return null
}

fun extractTarFile(tarFile: File, destDir: File) {
    FileInputStream(tarFile).use { input ->
        val header = ByteArray(512)
        var pendingLongName: String? = null
        while (true) {
            var read = 0
            while (read < 512) {
                val n = input.read(header, read, 512 - read)
                if (n == -1) return
                read += n
            }
            if (header.all { it == 0.toByte() }) return // end-of-archive (do zero blocks)
            val nameBytes = header.copyOfRange(0, 100)
            var name = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000')
            val prefix = String(header.copyOfRange(345, 500), Charsets.UTF_8).trimEnd('\u0000')
            if (prefix.isNotEmpty()) name = "$prefix/$name"
            val sizeStr = String(header.copyOfRange(124, 136), Charsets.UTF_8).trim().trimEnd('\u0000')
            val size = if (sizeStr.isEmpty()) 0L else sizeStr.toLongOrNull(8) ?: 0L
            val typeflag = header[156].toInt().toChar()
            val dataBlocks = ((size + 511) / 512)
            val skipBytes = dataBlocks * 512
            if (pendingLongName != null) {
                name = pendingLongName
                pendingLongName = null
            }
            when (typeflag) {
                'L' -> {
                    // GNU longname: data block agle entry ka naam hai.
                    val nameBuf = ByteArray(size.toInt().coerceAtLeast(0))
                    var got = 0
                    while (got < nameBuf.size) {
                        val n = input.read(nameBuf, got, nameBuf.size - got)
                        if (n == -1) break
                        got += n
                    }
                    pendingLongName = String(nameBuf, Charsets.UTF_8).trimEnd('\u0000')
                    skipFully(input, skipBytes - size)
                    continue
                }
                'x' -> {
                    // PAX extended header: `path=` record agle entry ka naam hai
                    // (lamba naam — ustar 100-char field me nahi samaata).
                    val data = ByteArray(size.toInt().coerceAtLeast(0))
                    var got = 0
                    while (got < data.size) {
                        val n = input.read(data, got, data.size - got)
                        if (n == -1) break
                        got += n
                    }
                    pendingLongName = parsePaxPath(data) ?: pendingLongName
                    skipFully(input, skipBytes - size)
                    continue
                }
                'g' -> {
                    // PAX global header: data skip karo.
                    skipFully(input, skipBytes)
                    continue
                }
                '0', '\u0000', ' ', '5' -> {
                    // Regular file ya directory — neeche handle hota hai.
                }
                else -> {
                    // Link/device/fifo: data skip karo, entry chhodo.
                    skipFully(input, skipBytes)
                    continue
                }
            }
            val safe = isSafeTarEntryPath(name)
            val target = File(destDir, name)
            if (typeflag == '5') {
                if (safe) target.mkdirs()
                continue
            }
            if (!safe) {
                skipFully(input, skipBytes)
                continue
            }
            target.parentFile?.mkdirs()
            val data = ByteArray(size.toInt())
            var got = 0
            while (got < data.size) {
                val n = input.read(data, got, data.size - got)
                if (n == -1) break
                got += n
            }
            target.writeBytes(data.copyOf(got))
            skipFully(input, skipBytes - size)
        }
    }
}

fun isSafeTarEntryPath(name: String): Boolean {
    if (name.isEmpty()) return false
    if (name.startsWith("/")) return false
    val parts = name.split("/")
    if (parts.any { it == ".." }) return false
    return true
}

/**
 * Local file changes track karo aur remote environment se sync karo.
 * Backends transport callbacks dete hain; manager mtime-based change detection,
 * deletion tracking, rate limiting aur transactional state sambhalta hai.
 */
class FileSyncManager(
    private val getFilesFn: GetFilesFn,
    private val uploadFn: UploadFn,
    private val deleteFn: DeleteFn,
    private val syncIntervalSeconds: Double = SYNC_INTERVAL_SECONDS,
    private val bulkUploadFn: BulkUploadFn? = null,
    private val bulkDownloadFn: BulkDownloadFn? = null,
    private val hermesHome: File? = null,
    private val credentialHostPathsFn: () -> Set<String> = { emptySet() },
    private val configSyncBackMaxBytes: (() -> Int?)? = null,
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    private val monotonicFn: () -> Double = { System.nanoTime() / 1e9 },
) {
    private val transactionLock = Any()
    private var syncedFiles: Map<String, Pair<Double, Long>> = emptyMap()
    private var pushedHashes: Map<String, String> = emptyMap()
    private val uploadOnlyHostPaths: MutableSet<String> = mutableSetOf()
    private var lastSyncTime: Double = 0.0 // monotonic; 0 se pehli sync chalti hai

    /** Ek sync cycle chalao: badli files upload karo, hati files delete karo. */
    fun sync(force: Boolean = false) {
        synchronized(transactionLock) {
            syncTransaction(force = force)
        }
    }

    private fun syncTransaction(force: Boolean = false) {
        if (!force && System.getenv(FORCE_SYNC_ENV).isNullOrEmpty() &&
            monotonicFn() - lastSyncTime < syncIntervalSeconds
        ) {
            return
        }
        val currentFiles = getFilesFn()
        uploadOnlyHostPaths.addAll(credentialHostPathsFn())
        val (toUpload, newFiles, toDelete) = planSync(currentFiles)

        if (toUpload.isEmpty() && toDelete.isEmpty()) {
            lastSyncTime = monotonicFn()
            return
        }

        val prevFiles = syncedFiles
        val prevHashes = pushedHashes
        try {
            val staging = Files.createTempDirectory("hermes-sync-push-").toFile()
            val newPushedHashes = mutableMapOf<String, String>()
            try {
                val stagedFiles = mutableListOf<Pair<String, String>>()
                for ((index, pair) in toUpload.withIndex()) {
                    val (hostPath, remotePath) = pair
                    val stagedPath = File(staging, index.toString())
                    Files.copy(File(hostPath).toPath(), stagedPath.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
                    newPushedHashes[remotePath] = sha256File(stagedPath.absolutePath)
                    stagedFiles.add(stagedPath.absolutePath to remotePath)
                }
                push(stagedFiles, toDelete)
            } finally {
                staging.deleteRecursively()
            }
            val updatedHashes = pushedHashes.toMutableMap()
            updatedHashes.putAll(newPushedHashes)
            for (p in toDelete) {
                newFiles.remove(p)
                updatedHashes.remove(p)
            }
            pushedHashes = updatedHashes
            syncedFiles = newFiles
            lastSyncTime = monotonicFn()
        } catch (e: Exception) {
            syncedFiles = prevFiles
            pushedHashes = prevHashes
            // lastSyncTime aage nahi badhata: fail par clock badhane se retry
            // sync_interval tak suppress ho jata — retry contract ke khilaf.
        }
    }

    fun planSync(
        currentFiles: List<Pair<String, String>>,
    ): Triple<List<Pair<String, String>>, MutableMap<String, Pair<Double, Long>>, List<String>> {
        val toUpload = mutableListOf<Pair<String, String>>()
        val newFiles = syncedFiles.toMutableMap()
        for ((hostPath, remotePath) in currentFiles) {
            val fileKey = fileMtimeKey(hostPath)
            if (fileKey == null || syncedFiles[remotePath] == fileKey) continue
            toUpload.add(hostPath to remotePath)
            newFiles[remotePath] = fileKey
        }
        val currentRemotePaths = currentFiles.map { it.second }.toSet()
        val toDelete = syncedFiles.keys.filter { it !in currentRemotePaths }
        return Triple(toUpload, newFiles, toDelete)
    }

    private fun push(toUpload: List<Pair<String, String>>, toDelete: List<String>) {
        if (toUpload.isNotEmpty() && bulkUploadFn != null) {
            bulkUploadFn?.invoke(toUpload)
        } else {
            for ((hostPath, remotePath) in toUpload) {
                uploadFn(hostPath, remotePath)
            }
        }
        if (toDelete.isNotEmpty()) {
            deleteFn(toDelete)
        }
    }

    // --- Sync-back: teardown par remote changes host par lao ---

    /** Remote `.hermes/` ko tar ke roop me download karo aur sirf badli files apply karo. */
    fun syncBack() {
        synchronized(transactionLock) {
            syncBackTransaction()
        }
    }

    private fun syncBackTransaction() {
        if (bulkDownloadFn == null) return
        // Kabhi commit hi nahi hua (initial push fail ya chala hi nahi): skip karo,
        // warna uninitialized remote .hermes/ par retry storm hoga.
        if (pushedHashes.isEmpty() && syncedFiles.isEmpty()) return

        val lockPath = File(hermesHome ?: defaultHermesHome(), ".sync.lock")
        lockPath.parentFile?.mkdirs()

        var lastExc: Exception? = null
        for (attempt in 0 until SYNC_BACK_MAX_RETRIES) {
            try {
                syncBackOnce(lockPath)
                return
            } catch (e: Exception) {
                lastExc = e
                if (attempt < SYNC_BACK_MAX_RETRIES - 1) {
                    sleepFn(SYNC_BACK_BACKOFF_SECONDS[attempt] * 1000)
                }
            }
        }
        // Saare attempts fail — warning ke saath chhodo (asal logger jaisa).
    }

    private fun syncBackOnce(lockPath: File) {
        syncBackLocked(lockPath)
    }

    private fun syncBackLocked(lockPath: File) {
        var channel: FileChannel? = null
        var lock: java.nio.channels.FileLock? = null
        try {
            channel = FileChannel.open(
                lockPath.toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE,
            )
            lock = channel.lock()
            syncBackImpl()
        } finally {
            try {
                lock?.release()
            } catch (_: Exception) {
            }
            try {
                channel?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun syncBackImpl() {
        val downloadFn = bulkDownloadFn ?: throw RuntimeException("_syncBackImpl called without bulkDownloadFn")
        val fileMapping: List<Pair<String, String>> = try {
            getFilesFn()
        } catch (_: Exception) {
            emptyList()
        }

        cleanupStaleSyncBackTemp()

        val tarFile = Files.createTempFile(syncBackTempPrefix(), ".tar").toFile()
        try {
            downloadFn(tarFile)
            val tarSize = try {
                tarFile.length()
            } catch (_: Exception) {
                0L
            }
            val maxBytes = syncBackMaxBytes(configSyncBackMaxBytes)
            if (tarSize > maxBytes) return // cap se bada tar — extraction skip

            val staging = Files.createTempDirectory(syncBackTempPrefix()).toFile()
            try {
                extractTarFile(tarFile, staging)
                val uploadOnly = uploadOnlyHostPaths + credentialHostPathsFn()
                var applied = 0
                val stagedFiles = staging.walkTopDown()
                    .filter { it.isFile }
                    .sortedBy { it.absolutePath }
                    .toList()
                for (stagedFile in stagedFiles) {
                    val rel = stagedFile.relativeTo(staging).path.replace(File.separatorChar, '/')
                    val remotePath = "/$rel"
                    applied += applyStagedFile(stagedFile.absolutePath, remotePath, fileMapping, uploadOnly)
                }
            } finally {
                staging.deleteRecursively()
            }
        } finally {
            try {
                tarFile.delete()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Ek extracted remote file ko host par copy karo agar push ke baad badli ho.
     * 1 = applied, 0 = skipped (unchanged, unmapped, ya upload-only credential).
     */
    fun applyStagedFile(
        stagedFile: String,
        remotePath: String,
        fileMapping: List<Pair<String, String>>,
        uploadOnlyHostPaths: Set<String>,
    ): Int {
        val pushedHash = pushedHashes[remotePath]
        if (pushedHash != null && sha256File(stagedFile) == pushedHash) {
            return 0 // push se unchanged
        }
        var hostPath = resolveHostPath(remotePath, fileMapping)
        if (hostPath == null) {
            hostPath = inferHostPath(remotePath, fileMapping, uploadOnlyHostPaths = uploadOnlyHostPaths)
            if (hostPath == null) return 0
        }
        if (isUploadOnlyHostPath(hostPath, uploadOnlyHostPaths)) return 0
        // Host bhi push ke baad badla aur remote bhi — remote version lagti hai (last-write-wins).
        File(hostPath).parentFile?.mkdirs()
        Files.copy(File(stagedFile).toPath(), File(hostPath).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
        return 1
    }

    fun resolveHostPath(remotePath: String, fileMapping: List<Pair<String, String>>? = null): String? =
        (fileMapping ?: emptyList()).firstOrNull { it.second == remotePath }?.first

    /**
     * Nayi remote file ke liye host path infer karo — path prefix match se:
     * existing remote->host pair jiska parent directory prefix kare.
     */
    fun inferHostPath(
        remotePath: String,
        fileMapping: List<Pair<String, String>>? = null,
        uploadOnlyHostPaths: Set<String> = emptySet(),
    ): String? {
        for ((host, remote) in fileMapping ?: emptyList()) {
            if (isUploadOnlyHostPath(host, uploadOnlyHostPaths)) continue
            val remoteDir = remote.substringBeforeLast('/', "")
            if (remotePath.startsWith("$remoteDir/")) {
                return File(File(host).parent, remotePath.substring(remoteDir.length + 1)).path
            }
        }
        return null
    }

    fun isUploadOnlyHostPath(hostPath: String, uploadOnlyHostPaths: Set<String>): Boolean =
        resolveHostPathStr(hostPath) in uploadOnlyHostPaths
}
