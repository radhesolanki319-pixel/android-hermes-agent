package com.hermes.agent.tools.environments

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * SSH remote execution environment — ControlMaster connection persistence ke saath.
 *
 * Asal roop: `tools/environments/ssh.py`.
 * PARITY_LIST §6c: "SSH environment (dusri machine par terminal)".
 *
 * Asal niyam (yaha bhi):
 * - Spawn-per-call: har execute() ek taaza `ssh ... bash -c` process spawn karta hai.
 * - Session snapshot env vars ko command ke paar bachata hai; CWD in-band stdout
 *   markers se persist karta hai. ControlMaster se connection reuse hota hai.
 * - Passthrough values har command par dobara forward hote hain (`SendEnv` me naam,
 *   ssh client ke env me values — secrets kabhi remote `bash -c` argv me nahi).
 *
 * Android roop / transport seam:
 * - Android device par `ssh`/`scp` binary hoti hi nahi — isliye actual bytes-on-the-wire
 *   [SshTransport] ke peeche hai. Default [LocalProcessTransport] system binaries
 *   use karta hai (agar ho toh); na ho toh constructor wahi clear error deta hai
 *   jo asal `_ensure_ssh_available` deta hai. Aane wali pure-Java SSH library
 *   (e.g. sshj) isi seam se plug hogi — command/env/sync logic usse independent hai.
 * - `tar` binary na ho toh bulk upload Kotlin tar builder se hota hai (wahi ustar stream).
 */
fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    return digest.digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** SSH client process spawn ka seam — test/fake transport isi se badla jata hai. */
interface SshTransport {
    /** `ssh` aur `scp` dono available hain? */
    fun isSshAvailable(): Boolean
    fun runCapture(cmd: List<String>, timeoutSeconds: Double, env: Map<String, String>? = null): CapturedProcess
    fun popenBash(cmd: List<String>, stdinData: String?, env: Map<String, String>? = null): EnvProcessHandle
    /** Spawn jisme stderr stdout se alag rahe (bulk tar stream ke liye). */
    fun popenSplitStreams(cmd: List<String>, stdinData: String?, env: Map<String, String>? = null): EnvProcessHandle =
        popenBash(cmd, stdinData, env)
    /** stdout seedha file me (bulk download — bade tar ko memory me nahi rakhte). */
    fun runToFile(cmd: List<String>, destFile: File, timeoutSeconds: Double, env: Map<String, String>? = null): CapturedProcess
    /** `subprocess.run` jaisa ek-shot run (cleanup ka `-O exit` — asal bhi seedha run karta hai, capture nahi). */
    fun runProcess(cmd: List<String>, timeoutSeconds: Double): CapturedProcess = runCapture(cmd, timeoutSeconds)
    /** GNU `tar` binary available hai? (bulk upload path ke liye) */
    fun tarAvailable(): Boolean
}

fun whichOnPath(tool: String): File? {
    val path = System.getenv("PATH") ?: return null
    for (dir in path.split(":")) {
        if (dir.isEmpty()) continue
        val candidate = File(dir, tool)
        if (candidate.isFile && candidate.canExecute()) return candidate
    }
    return null
}

/** System `ssh`/`scp`/`tar` binaries par based transport (agar device par ho toh). */
object LocalProcessTransport : SshTransport {
    override fun isSshAvailable(): Boolean = whichOnPath("ssh") != null && whichOnPath("scp") != null

    override fun runCapture(cmd: List<String>, timeoutSeconds: Double, env: Map<String, String>?): CapturedProcess =
        DefaultProcessTransport.runCapture(cmd, timeoutSeconds, false, env)

    override fun popenBash(cmd: List<String>, stdinData: String?, env: Map<String, String>?): EnvProcessHandle =
        popenBashInternal(cmd, stdinData, env)

    override fun popenSplitStreams(cmd: List<String>, stdinData: String?, env: Map<String, String>?): EnvProcessHandle =
        popenBashInternal(cmd, stdinData, env, mergeStderr = false)

    override fun runToFile(cmd: List<String>, destFile: File, timeoutSeconds: Double, env: Map<String, String>?): CapturedProcess {
        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(false)
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        pb.redirectOutput(destFile)
        if (env != null) {
            pb.environment().clear()
            pb.environment().putAll(env)
        }
        val proc = pb.start()
        val stderrBytes = java.io.ByteArrayOutputStream()
        val errThread = Thread { try { proc.errorStream.copyTo(stderrBytes) } catch (_: Exception) {} }
        errThread.isDaemon = true
        errThread.start()
        val finished = proc.waitFor((timeoutSeconds * 1000).toLong(), TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            proc.waitFor(5, TimeUnit.SECONDS)
            throw ProcessTimeoutException(cmd, timeoutSeconds)
        }
        errThread.join(2000)
        return CapturedProcess(proc.exitValue(), "", stderrBytes.toByteArray().toString(Charsets.UTF_8))
    }

    override fun tarAvailable(): Boolean = whichOnPath("tar") != null
}

fun syncError(reason: String, subject: String, what: String = "the SSH connection"): EnvironmentConnectionError =
    EnvironmentConnectionError(reason, retryHint = "$subject failed — verify $what is healthy, then retry.")

/**
 * Remote machine par SSH se commands chalao.
 *
 * Constructor turant connect karta hai (asal `__init__` jaisa): socket tay karo,
 * ssh available check karo, connection establish karo, remote home detect karo,
 * remote dirs banao, files sync karo, session init karo. `probeOnly` par sirf
 * connection check hota hai (apna per-instance socket, cleanup kabhi agent ke
 * shared master ko band nahi karta).
 */
class SshEnvironment(
    val host: String,
    val user: String,
    cwd: String = "~",
    timeout: Int = 60,
    val port: Int = 22,
    val keyPath: String = "",
    probeOnly: Boolean = false,
    syncFiles: Boolean = true,
    val transport: SshTransport = LocalProcessTransport,
    hermesHome: File? = null,
    controlDirOverride: File? = null,
    passthroughPolicy: PassthroughPolicy = NoPassthroughPolicy,
    sudoSource: SudoPasswordSource = HeadlessSudoPasswordSource,
    private val envPolicy: EnvPolicy = EnvPolicy(),
    private val hermesEnvLoader: HermesEnvLoader? = null,
    private val credentialMounts: () -> List<Map<String, String>> = { emptyList() },
    private val skillsFiles: (String) -> List<Map<String, String>> = { emptyList() },
    private val cacheFiles: (String) -> List<Map<String, String>> = { emptyList() },
) : BaseEnvironment(
    cwd = cwd,
    timeout = timeout,
    hermesHome = hermesHome,
    passthroughPolicy = passthroughPolicy,
    sudoSource = sudoSource,
) {
    override val profileScopedPassthrough: Boolean = true
    override val sudoNopasswdProbeSupported: Boolean = true

    val controlDir: File
    val controlSocket: File
    var remoteHome: String = ""
        private set
    var remoteHomeDetected: Boolean = false
        private set
    private var syncManager: FileSyncManager? = null
    private var cleanedUp: Boolean = false

    init {
        controlDir = controlDirOverride ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp", "hermes-ssh")
        controlDir.mkdirs()
        // Short, deterministic socket naam: macOS ke 104-byte sun_path limit ke andar
        // rehna hai, aur reconnects par stability se ControlMaster reuse chalta hai.
        var socketKey = "$user@$host:$port"
        if (probeOnly) {
            socketKey = "$socketKey:probe:$sessionId"
        }
        val socketId = sha256Hex(socketKey).substring(0, 16)
        controlSocket = File(controlDir, "$socketId.sock")
        ensureSshAvailable()
        establishConnection()
        if (!probeOnly) {
            remoteHomeDetected = false
            remoteHome = detectRemoteHome()
            if (syncFiles) {
                ensureRemoteDirs()
                syncManager = FileSyncManager(
                    getFilesFn = { iterSyncFiles("$remoteHome/.hermes", credentialMounts, skillsFiles, cacheFiles) },
                    uploadFn = { hostPath, remotePath -> scpUpload(hostPath, remotePath) },
                    deleteFn = { remotePaths -> sshDelete(remotePaths) },
                    bulkUploadFn = { files -> sshBulkUpload(files) },
                    bulkDownloadFn = { dest -> sshBulkDownload(dest) },
                    hermesHome = hermesHome,
                )
                syncManager?.sync(force = true)
            }
            initSession()
        }
    }

    /** Fail fast — clear error jab SSH client available na ho. */
    fun ensureSshAvailable() {
        if (!transport.isSshAvailable()) {
            throw RuntimeException(
                "SSH is not installed or not in PATH. Install OpenSSH client: apt install openssh-client",
            )
        }
    }

    /** Ek ControlMaster per SendEnv name-set: mux master sirf unhi env names ko relay karta hai jinse woh khud start hua tha. */
    fun controlSocketFor(sendEnv: Collection<String>): File {
        val plain = controlSocket
        if (sendEnv.isEmpty()) return plain
        // Asal `_control_socket_for` sort NAHI karta (sort sirf
        // `_build_ssh_command` me hota hai) — order yaha jaisa aaya waisa hi.
        val digest = sha256Hex(sendEnv.joinToString(" ")).substring(0, 8)
        val stem = plain.nameWithoutExtension
        return File(plain.parentFile, "${stem.substring(0, minOf(8, stem.length))}$digest.sock")
    }

    /** Plain socket + har SendEnv-set sibling (shared 8-char target prefix). */
    fun controlSockets(): List<File> {
        val plain = controlSocket
        val prefix = plain.nameWithoutExtension.substring(0, minOf(8, plain.nameWithoutExtension.length))
        val siblings = try {
            controlDir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".sock") }
                ?.sortedBy { it.name } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        return listOf(plain) + siblings.filter { it != plain }
    }

    /** Port/key flags — ssh (`-p`) aur scp (`-P`) share karte hain. */
    fun targetFlags(portFlag: String): List<String> {
        val flags = if (port != 22) listOf(portFlag, port.toString()) else emptyList()
        return flags + if (keyPath.isNotEmpty()) listOf("-i", keyPath) else emptyList()
    }

    fun buildSshCommand(extraArgs: List<String>? = null, sendEnv: Iterable<String> = emptyList()): List<String> {
        val sortedSendEnv = sendEnv.sorted()
        val cmd = mutableListOf("ssh")
        if (SSH_MULTIPLEX) {
            cmd += listOf("-o", "ControlPath=${controlSocketFor(sortedSendEnv)}",
                "-o", "ControlMaster=auto", "-o", "ControlPersist=300")
        }
        cmd += listOf("-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=accept-new", "-o", "ConnectTimeout=10")
        // Naam hi; values ssh client ke apne environment se jati hain (remote command text me kabhi nahi).
        for (name in sortedSendEnv) {
            cmd += listOf("-o", "SendEnv=$name")
        }
        cmd += targetFlags("-p")
        cmd += extraArgs ?: emptyList()
        cmd += "$user@$host"
        return cmd
    }

    fun runSsh(remoteCmd: String, timeout: Double): CapturedProcess =
        transport.runCapture(buildSshCommand() + remoteCmd, timeoutSeconds = timeout)

    fun runSshChecked(remoteCmd: String, timeout: Double, reason: String, subject: String) {
        val result = runSsh(remoteCmd, timeout)
        if (result.returncode != 0) {
            throw syncError("$reason: ${result.stderr.trim()}", subject)
        }
    }

    private fun establishConnection() {
        val result: CapturedProcess = try {
            runSsh("echo 'SSH connection established'", timeout = 15.0)
        } catch (e: ProcessTimeoutException) {
            throw EnvironmentConnectionError(
                "SSH connection to $user@$host timed out",
                retryHint = "Check that $host is up and reachable on port $port " +
                    "and that sshd is running, then retry.",
            )
        }
        if (result.returncode != 0) {
            val errorMsg = result.stderr.trim().ifEmpty { result.stdout.trim() }
            throw EnvironmentConnectionError(
                "SSH connection failed: $errorMsg",
                retryHint = "Check that $host is up, sshd is running on port $port, and " +
                    "$user can log in with the configured key, then retry — " +
                    "the connection is re-established automatically.",
            )
        }
    }

    /** Remote user ka home directory detect karo. */
    fun detectRemoteHome(): String {
        try {
            val result = runSsh("echo \$HOME", timeout = 10.0)
            if (result.returncode == 0 && result.stdout.trim().isNotEmpty()) {
                remoteHomeDetected = true
                return result.stdout.trim()
            }
        } catch (_: Exception) {
        }
        return if (user == "root") "/root" else "/home/$user"
    }

    /** Base ~/.hermes directory tree remote par ek SSH call me banao. */
    fun ensureRemoteDirs() {
        val base = "$remoteHome/.hermes"
        runSsh(
            quotedMkdirCommand(listOf(base, "$base/skills", "$base/credentials", "$base/cache")),
            timeout = 10.0,
        )
    }

    /** Ek file scp se upload karo (ControlMaster ke upar). */
    fun scpUpload(hostPath: String, remotePath: String) {
        runSsh("mkdir -p ${shellQuote(File(remotePath).parent ?: "")}", timeout = 10.0)
        val scpCmd = mutableListOf("scp")
        if (SSH_MULTIPLEX) {
            scpCmd += listOf("-o", "ControlPath=$controlSocket")
        }
        scpCmd += targetFlags("-P") + listOf(hostPath, "$user@$host:$remotePath")
        val result = transport.runCapture(scpCmd, timeoutSeconds = 30.0)
        if (result.returncode != 0) {
            throw syncError("scp failed: ${result.stderr.trim()}", "File sync to $user@$host")
        }
    }

    /**
     * Kai files ek tar-over-SSH stream me upload karo: local `tar c` ek SSH
     * connection se pipe hokar remote `tar x` tak, ek batched `mkdir -p` ke baad.
     */
    fun sshBulkUpload(files: List<Pair<String, String>>) {
        if (files.isEmpty()) return
        val base = "$remoteHome/.hermes"
        val parents = uniqueParentDirs(files)
        if (parents.isNotEmpty()) {
            runSshChecked(quotedMkdirCommand(parents), 30.0, "remote mkdir failed", "Remote directory setup on $host")
        }
        val staging = Files.createTempDirectory("hermes-ssh-bulk-").toFile()
        try {
            val staged = mutableListOf<Pair<File, String>>()
            for ((hostPath, remotePath) in files) {
                val relRemote = relativizeRemotePath(remotePath, base)
                val stagedFile = File(staging, relRemote)
                stagedFile.parentFile?.mkdirs()
                try {
                    Files.createSymbolicLink(stagedFile.toPath(), File(hostPath).absoluteFile.toPath())
                } catch (_: Exception) {
                    // Symlink na ban paye (e.g. Windows Developer Mode band) toh plain copy.
                    Files.copy(File(hostPath).toPath(), stagedFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                staged.add(stagedFile to relRemote)
            }
            val sshCmd = buildSshCommand() + "tar xf - --no-overwrite-dir -C ${shellQuote(base)}"
            if (transport.tarAvailable()) {
                bulkUploadViaExternalTar(staging, sshCmd)
            } else {
                bulkUploadViaKotlinTar(staged, sshCmd)
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun relativizeRemotePath(remotePath: String, base: String): String {
        // os.path.relpath jaisa (donon POSIX paths hain) — "."/".." lexically resolve karo.
        fun normalize(parts: List<String>): List<String> {
            val out = mutableListOf<String>()
            for (part in parts) {
                when (part) {
                    "", "." -> {}
                    ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1) else out.add("..")
                    else -> out.add(part)
                }
            }
            return out
        }
        val baseParts = normalize(base.split("/").filter { it.isNotEmpty() })
        val pathParts = normalize(remotePath.split("/").filter { it.isNotEmpty() })
        var common = 0
        while (common < baseParts.size && common < pathParts.size && baseParts[common] == pathParts[common]) {
            common++
        }
        val ups = baseParts.size - common
        val rel = (List(ups) { ".." } + pathParts.drop(common)).joinToString("/")
        if (rel.isEmpty() || rel == "." || rel.startsWith("../")) {
            throw RuntimeException("remote path ${pythonRepr(remotePath)} escapes sync base ${pythonRepr(base)}")
        }
        return rel
    }

    /** Ek stream ko buffer me drain karne wala daemon thread (pipe bharne se roko). */
    private fun drainTo(stream: java.io.InputStream?, sink: java.io.ByteArrayOutputStream): Thread {
        val thread = Thread {
            try {
                val s = stream ?: return@Thread
                val buf = ByteArray(8192)
                while (true) {
                    val n = s.read(buf)
                    if (n <= 0) break
                    sink.write(buf, 0, n)
                }
            } catch (_: Exception) {
            }
        }
        thread.isDaemon = true
        thread.start()
        return thread
    }

    private fun bulkUploadViaExternalTar(staging: File, sshCmd: List<String>) {
        val tarProc = transport.popenSplitStreams(listOf("tar", "-chf", "-", "-C", staging.absolutePath, "."), stdinData = null)
        val sshProc: EnvProcessHandle
        try {
            sshProc = transport.popenSplitStreams(sshCmd, stdinData = null)
        } catch (e: Exception) {
            tarProc.kill()
            tarProc.wait(5000)
            throw e
        }
        val tarStderrBytes = java.io.ByteArrayOutputStream()
        val sshStdoutBytes = java.io.ByteArrayOutputStream()
        val sshStderrBytes = java.io.ByteArrayOutputStream()
        val tarErrThread = drainTo(tarProc.stderr, tarStderrBytes)
        val sshOutThread = drainTo(sshProc.stdout, sshStdoutBytes)
        val sshErrThread = drainTo(sshProc.stderr, sshStderrBytes)
        // tar stdout -> ssh stdin pump (tar_proc.stdout.close() jaisa: ssh jaldi
        // exit kare toh tar ko SIGPIPE mile).
        val pumpFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        val pump = Thread {
            try {
                val input = tarProc.stdout ?: return@Thread
                val out = sshProc as? StdinWritable
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (out == null) break
                    out.writeStdin(buf.copyOf(n))
                }
            } catch (_: Exception) {
                pumpFailed.set(true)
            } finally {
                try {
                    (sshProc as? StdinWritable)?.closeStdin()
                } catch (_: Exception) {
                }
            }
        }
        pump.isDaemon = true
        pump.start()
        val sshDone = waitWithTimeout(sshProc, 120_000)
        if (!sshDone) {
            tarProc.kill()
            sshProc.kill()
            tarProc.wait(5000)
            sshProc.wait(5000)
            throw EnvironmentConnectionError(
                "SSH bulk upload timed out",
                retryHint = "Bulk file sync to $host timed out — check the connection and retry.",
            )
        }
        if (pumpFailed.get()) {
            // ssh stdin band hua (ssh jaldi exit) — tar ko SIGPIPE jaisa kill.
            tarProc.kill()
        }
        // tar ke khatm hone ka 10s intezaar (communicate jaisa).
        val tarDone = waitWithTimeout(tarProc, 10_000)
        if (!tarDone) {
            tarProc.kill()
            sshProc.kill()
            tarProc.wait(5000)
            sshProc.wait(5000)
            throw EnvironmentConnectionError(
                "SSH bulk upload timed out",
                retryHint = "Bulk file sync to $host timed out — check the connection and retry.",
            )
        }
        pump.join(2000)
        tarErrThread.join(2000)
        sshOutThread.join(2000)
        sshErrThread.join(2000)
        val tarRc = tarProc.returncode ?: -1
        val sshRc = sshProc.returncode ?: -1
        if (tarRc != 0) {
            throw RuntimeException("tar create failed (rc=$tarRc): ${tarStderrBytes.toString(Charsets.UTF_8).trim()}")
        }
        if (sshRc != 0) {
            throw syncError(
                "tar extract over SSH failed (rc=$sshRc): ${sshStderrBytes.toString(Charsets.UTF_8).trim()}",
                "File sync over SSH to $host",
                what = "the connection",
            )
        }
    }

    private fun bulkUploadViaKotlinTar(staged: List<Pair<File, String>>, sshCmd: List<String>) {
        val tarBytes = buildTarBytes(staged)
        val sshProc = transport.popenSplitStreams(sshCmd, stdinData = null)
        val sshStderrBytes = java.io.ByteArrayOutputStream()
        val sshErrThread = drainTo(sshProc.stderr, sshStderrBytes)
        val sshOutThread = drainTo(sshProc.stdout, java.io.ByteArrayOutputStream())
        val writer = Thread {
            try {
                (sshProc as? StdinWritable)?.writeStdin(tarBytes)
            } catch (_: Exception) {
            } finally {
                try {
                    (sshProc as? StdinWritable)?.closeStdin()
                } catch (_: Exception) {
                }
            }
        }
        writer.isDaemon = true
        writer.start()
        val done = waitWithTimeout(sshProc, 120_000)
        writer.join(2000)
        sshErrThread.join(2000)
        sshOutThread.join(2000)
        if (!done) {
            sshProc.kill()
            sshProc.wait(5000)
            throw EnvironmentConnectionError(
                "SSH bulk upload timed out",
                retryHint = "Bulk file sync to $host timed out — check the connection and retry.",
            )
        }
        val sshRc = sshProc.returncode ?: -1
        if (sshRc != 0) {
            throw syncError(
                "tar extract over SSH failed (rc=$sshRc): ${sshStderrBytes.toString(Charsets.UTF_8).trim()}",
                "File sync over SSH to $host",
                what = "the connection",
            )
        }
    }

    /** Ustar archive banao (regular files, sorted order) — GNU tar -ch jaisa stream. */
    fun buildTarBytes(staged: List<Pair<File, String>>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for ((file, relPath) in staged.sortedBy { it.second }) {
            val data = file.readBytes()
            out.write(tarHeader(relPath, data.size.toLong(), isDir = false))
            out.write(data)
            val pad = ((512 - (data.size % 512)) % 512)
            if (pad > 0) out.write(ByteArray(pad))
        }
        out.write(ByteArray(1024)) // do zero blocks = end-of-archive
        return out.toByteArray()
    }

    private fun tarHeader(name: String, size: Long, isDir: Boolean): ByteArray {
        val header = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        nameBytes.copyInto(header, 0, 0, minOf(nameBytes.size, 100))
        // mode 0644, uid/gid 0, mtime 0 — ustar format.
        "0000644\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 100)
        "0000000\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 108)
        "0000000\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 116)
        val sizeOctal = "%011o\u0000".format(size).toByteArray(Charsets.UTF_8)
        sizeOctal.copyInto(header, 124)
        "00000000000\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 136)
        // chksum field pehle spaces se bharo, phir compute karo.
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = if (isDir) '5'.code.toByte() else '0'.code.toByte()
        "ustar\u0000".toByteArray(Charsets.UTF_8).copyInto(header, 257)
        "00".toByteArray(Charsets.UTF_8).copyInto(header, 263)
        var sum = 0
        for (b in header) sum += b.toInt() and 0xFF
        "%06o\u0000 ".format(sum).toByteArray(Charsets.UTF_8).copyInto(header, 148)
        return header
    }

    private fun waitWithTimeout(proc: EnvProcessHandle, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (proc.poll() == null) {
            if (System.currentTimeMillis() > deadline) return false
            Thread.sleep(50)
        }
        return true
    }

    /** Remote .hermes/ ko tar archive ke roop me download karo. */
    fun sshBulkDownload(dest: File) {
        // Tar from / with the full path so archive entries keep absolute paths
        // (home/user/.hermes/skills/f.py), matching _pushed_hashes keys.
        val relBase = "$remoteHome/.hermes".trimStart('/')
        // Live sockets inside .hermes (gateway.sock and friends) cannot be archived.
        val sshCmd = buildSshCommand() + "tar cf - --exclude='*.sock' -C / ${shellQuote(relBase)}"
        val result = transport.runToFile(sshCmd, dest, timeoutSeconds = 120.0)
        if (result.returncode != 0) {
            val stderr = result.stderr.trim()
            // Sirf rc=2 tolerated, aur sirf jab har diagnostic line ": socket ignored" par end ho.
            val diagnosticLines = stderr.split("\n").filter { it.trim().isNotEmpty() }
            val tolerated = result.returncode == 2 && diagnosticLines.isNotEmpty() &&
                diagnosticLines.all { it.endsWith(": socket ignored") }
            if (!tolerated) {
                throw syncError("SSH bulk download failed: $stderr", "File sync from $host")
            }
        }
    }

    fun sshDelete(remotePaths: List<String>) {
        runSshChecked(quotedRmCommand(remotePaths), 10.0, "remote rm failed", "Remote file cleanup on $host")
    }

    override fun beforeExecute() {
        syncManager?.sync() // rate-limited internally
    }

    /**
     * Passthrough allowlist ko aage bhejo — `SendEnv` me naam, ssh client ke env
     * me values, taaki secrets kabhi remote `bash -c` argv me na aayein.
     * Remote sshd ko unhe `AcceptEnv` karna hota hai.
     */
    override fun runBash(
        cmdString: String,
        login: Boolean,
        timeout: Int,
        stdinData: String?,
    ): EnvProcessHandle {
        val (values, unsetNames) = resolvePassthroughEnv(
            hermesEnvLoader = hermesEnvLoader,
            passthroughKeys = passthroughPolicy.getAllPassthrough(),
            multiplexActive = passthroughPolicy.isMultiplexActive(),
            isGlobalEnv = { passthroughPolicy.isGlobalEnv(it) },
            resolvePassthroughValue = { name, fallback -> passthroughPolicy.resolvePassthroughValue(name, fallback) },
            envPolicy = envPolicy,
            processEnv = passthroughPolicy.processEnv(),
        )
        val cmd = buildSshCommand(sendEnv = values.keys) +
            bashArgv(shellQuote(prependUnset(cmdString, unsetNames)), login)
        val clientEnv = clientEnvWith(values)
        return transport.popenBash(cmd, stdinData, env = clientEnv)
    }

    override fun cleanup() {
        if (cleanedUp) return
        cleanedUp = true
        syncManager?.let {
            it.syncBack()
        }
        for (socket in controlSockets()) {
            if (!socket.exists()) continue
            try {
                val cmd = listOf("ssh", "-o", "ControlPath=$socket", "-O", "exit", "$user@$host")
                transport.runProcess(cmd, timeoutSeconds = 5.0)
            } catch (_: Exception) {
            }
            try {
                socket.delete()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        /** Windows OpenSSH me Unix-socket ControlMaster nahi hota — Android/Linux par hamesha on. */
        const val SSH_MULTIPLEX: Boolean = true
    }
}
