package com.hermes.agent.tools.environments

import java.io.File
import java.util.UUID
import kotlinx.serialization.json.contentOrNull

/**
 * Singularity/Apptainer persistent container environment — asal
 * `tools/environments/singularity.py` (`SingularityEnvironment`) ka Android roop.
 * PARITY_LIST §6c, line 231.
 *
 * Asal niyam (yaha bhi):
 * - Security-hardened: `--containall`, `--no-home`, capability dropping (instance
 *   start flags); resource limits (`--memory`, `--cpus`); persistence writable
 *   overlay dirs se (sessions ke paar bachte hain).
 * - Spawn-per-call: har execute() ek taaza `apptainer exec instance://... bash -c`
 *   process spawn karta hai. Session snapshot env vars ko command ke paar bachata
 *   hai; CWD in-band stdout markers se persist karta hai (base).
 * - SIF: `docker://` image ek baar build hokar cache hoti hai (`.apptainer/`
 *   cache dir); build fail/timeout ho toh docker:// URL par fallback.
 * - Scratch dir: `TERMINAL_SCRATCH_DIR` override, warna writable `/scratch`
 *   (HPC), warna sandbox dir ke andar `singularity/`.
 *
 * Android roop / transport seam:
 * - Phone par `apptainer`/`singularity` binary hoti hi nahi — isliye saare process
 *   calls [ProcessTransport] (asal `run_capture` / `_popen_bash`) ke peeche hain.
 *   Default [DefaultProcessTransport] system binaries use karta hai (agar ho toh);
 *   binary na ho toh constructor wahi clear error deta hai jo asal
 *   `_ensure_singularity_available` deta hai. Command/SIF/snapshot logic seam se
 *   independent hai aur oracle se asal Python ke khilaf jaancha gaya hai.
 */

/** Singularity snapshot store — asal `_snapshot_store()` (`<home>/singularity_snapshots.json`). */
fun singularitySnapshotStoreFile(hermesHome: File?): File =
    File(hermesHome ?: defaultHermesHome(), "singularity_snapshots.json")

fun loadSingularitySnapshots(hermesHome: File?): Map<String, String> {
    val data = loadJsonStore(singularitySnapshotStoreFile(hermesHome))
    val out = mutableMapOf<String, String>()
    for ((k, v) in data) {
        val s = (v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        if (s != null) out[k] = s
    }
    return out
}

fun saveSingularitySnapshots(hermesHome: File?, data: Map<String, String>) {
    saveJsonStore(
        singularitySnapshotStoreFile(hermesHome),
        data.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) },
    )
}

/**
 * Asal `_find_singularity_executable()`: `apptainer` pehle, phir `singularity`.
 * `which` seam hai (test me fake PATH).
 */
fun findSingularityExecutable(which: (String) -> String?): String {
    for (exe in listOf("apptainer", "singularity")) {
        if (which(exe) != null) return exe
    }
    throw RuntimeException(
        "Neither 'apptainer' nor 'singularity' was found in PATH. " +
            "Install Apptainer (https://apptainer.org/docs/admin/main/installation.html) " +
            "or Singularity and ensure the CLI is available.",
    )
}

/** Asal `_ensure_singularity_available()`: binary dhoondo aur `version` se verify karo. */
fun ensureSingularityAvailable(transport: ProcessTransport = DefaultProcessTransport): String {
    val exe = findSingularityExecutable { whichOnPath(it)?.absolutePath }
    val result = try {
        runCapture(listOf(exe, "version"), timeoutSeconds = 10.0, transport = transport)
    } catch (e: ProcessTimeoutException) {
        throw RuntimeException("'$exe version' timed out.")
    } catch (e: java.io.IOException) {
        throw RuntimeException("Singularity backend selected but '$exe' could not be executed.")
    }
    if (result.returncode != 0) {
        val stderr = result.stderr.trim().take(200)
        throw RuntimeException("'$exe version' failed (exit code ${result.returncode}): $stderr")
    }
    return exe
}

/** Asal `_get_scratch_dir()`. */
fun singularityScratchDir(hermesHome: File?, env: Map<String, String> = System.getenv()): File {
    val custom = env["TERMINAL_SCRATCH_DIR"]
    val scratchPath = if (custom != null) {
        File(custom)
    } else {
        var p = File(getSandboxDir(hermesHome), "singularity")
        val scratch = File("/scratch")
        if (scratch.exists() && scratch.canWrite()) {
            p = File(File(scratch, env["USER"] ?: "hermes"), "hermes-agent")
        }
        p
    }
    scratchPath.mkdirs()
    return scratchPath
}

/** Asal `_get_apptainer_cache_dir()`. */
fun apptainerCacheDir(hermesHome: File?, env: Map<String, String> = System.getenv()): File {
    val cacheDir = env["APPTAINER_CACHEDIR"]
    val cachePath = if (cacheDir != null) File(cacheDir) else File(singularityScratchDir(hermesHome, env), ".apptainer")
    cachePath.mkdirs()
    return cachePath
}

private val sifBuildLock = Any()

/**
 * Asal `_get_or_build_sif()`: `.sif` file ya non-`docker://` image jaisi ki taisi;
 * `docker://` URL ek baar build hokar cache hoti hai; build fail/timeout ho toh
 * docker:// URL par fallback. `buildEnv` = build subprocess ka env
 * (`build_subprocess_env` jaisa + `APPTAINER_TMPDIR`/`APPTAINER_CACHEDIR`).
 */
fun getOrBuildSif(
    image: String,
    executable: String = "apptainer",
    transport: ProcessTransport = DefaultProcessTransport,
    hermesHome: File? = null,
    env: Map<String, String> = System.getenv(),
    buildEnv: Map<String, String>? = null,
): String {
    if ((image.endsWith(".sif") && File(image).exists()) || !image.startsWith("docker://")) {
        return image
    }
    val imageName = image.replace("docker://", "").replace("/", "-").replace(":", "-")
    val cacheDir = apptainerCacheDir(hermesHome, env)
    val sifPath = File(cacheDir, "$imageName.sif")
    if (sifPath.exists()) return sifPath.absolutePath
    synchronized(sifBuildLock) {
        if (sifPath.exists()) return sifPath.absolutePath
        val tmpDir = File(cacheDir, "tmp").apply { mkdirs() }
        val buildEnvMap = (buildEnv ?: env).toMutableMap()
        buildEnvMap["APPTAINER_TMPDIR"] = tmpDir.absolutePath
        buildEnvMap["APPTAINER_CACHEDIR"] = cacheDir.absolutePath
        try {
            val result = runCapture(
                listOf(executable, "build", sifPath.absolutePath, image),
                timeoutSeconds = 600.0,
                env = buildEnvMap,
                transport = transport,
            )
            if (result.returncode != 0) return image // warning ke saath fallback
            return sifPath.absolutePath
        } catch (e: ProcessTimeoutException) {
            if (sifPath.exists()) sifPath.delete()
            return image
        } catch (_: Exception) {
            return image
        }
    }
}

/**
 * Hardened Singularity/Apptainer container with resource limits and persistence.
 *
 * Constructor turant instance start karta hai (asal `__init__` jaisa): binary
 * verify karo, SIF build/resolve karo, overlay dir banao (persistent ho toh),
 * instance start karo, session init karo.
 */
class SingularityEnvironment(
    image: String,
    cwd: String = "~",
    timeout: Int = 60,
    cpu: Float = 0f,
    memory: Int = 0,
    disk: Int = 0,
    persistentFilesystem: Boolean = false,
    taskId: String = "default",
    val transport: ProcessTransport = DefaultProcessTransport,
    hermesHome: File? = null,
    private val credentialMounts: () -> List<Map<String, String>> = { emptyList() },
    private val skillsMounts: () -> List<Map<String, String>> = { emptyList() },
    hostEnv: Map<String, String> = System.getenv(),
    passthroughPolicy: PassthroughPolicy = NoPassthroughPolicy,
    sudoSource: SudoPasswordSource = HeadlessSudoPasswordSource,
) : BaseEnvironment(
    cwd = cwd,
    timeout = timeout,
    hermesHome = hermesHome,
    passthroughPolicy = passthroughPolicy,
    sudoSource = sudoSource,
) {
    override val sudoNopasswdProbeSupported: Boolean = true

    val executable: String
    val resolvedImage: String
    val instanceId: String = "hermes_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
    private var instanceStarted: Boolean = false
    private val persistent = persistentFilesystem
    private val taskIdValue = taskId
    private val cpuValue = cpu
    private val memoryValue = memory
    private val overlayDir: File?

    init {
        // `disk` asal signature me hai par body me use nahi hota — parity ke liye accept kiya.
        @Suppress("UNUSED_PARAMETER")
        val unusedDisk = disk
        executable = ensureSingularityAvailable(transport)
        resolvedImage = getOrBuildSif(image, executable, transport, hermesHome, hostEnv)
        overlayDir = if (persistent) {
            File(
                File(singularityScratchDir(hermesHome, hostEnv), "hermes-overlays"),
                "overlay-${sanitizeTaskIdForPath(taskId)}",
            ).apply { mkdirs() }
        } else {
            null
        }
        startInstance()
        initSession()
    }

    /** Asal `_start_instance()`: hardened flags + mounts + limits + image + id. */
    fun startInstance() {
        val cmd = mutableListOf(executable, "instance", "start", "--containall", "--no-home")
        if (persistent && overlayDir != null) {
            cmd += listOf("--overlay", overlayDir.absolutePath)
        } else {
            cmd += "--writable-tmpfs"
        }
        try {
            for (entry in credentialMounts() + skillsMounts()) {
                val host = entry["host_path"]
                val container = entry["container_path"]
                if (host != null && container != null) {
                    cmd += listOf("--bind", "$host:$container:ro")
                }
            }
        } catch (_: Exception) {
        }
        if (memoryValue > 0) cmd += listOf("--memory", "${memoryValue}M")
        if (cpuValue > 0) cmd += listOf("--cpus", cpuValue.toString())
        cmd += listOf(resolvedImage, instanceId)
        val result = try {
            runCapture(cmd, timeoutSeconds = 120.0, transport = transport)
        } catch (e: ProcessTimeoutException) {
            throw RuntimeException("Instance start timed out")
        }
        if (result.returncode != 0) {
            throw RuntimeException("Failed to start instance: ${result.stderr}")
        }
        instanceStarted = true
    }

    override fun runBash(
        cmdString: String,
        login: Boolean,
        timeout: Int,
        stdinData: String?,
    ): EnvProcessHandle {
        if (!instanceStarted) throw RuntimeException("Singularity instance not started")
        val cmd = mutableListOf(executable, "exec", "instance://$instanceId") + bashArgv(cmdString, login)
        return transport.popenBash(cmd, stdinData, env = null)
    }

    /** Instance band karo; persistent ho toh overlay dir snapshot store me bacha lo. */
    override fun cleanup() {
        if (instanceStarted) {
            try {
                runCapture(
                    listOf(executable, "instance", "stop", instanceId),
                    timeoutSeconds = 30.0,
                    transport = transport,
                )
            } catch (_: Exception) {
            }
            instanceStarted = false
        }
        if (persistent && overlayDir != null) {
            val snapshots = loadSingularitySnapshots(hermesHome).toMutableMap()
            snapshots[taskIdValue] = overlayDir.absolutePath
            saveSingularitySnapshots(hermesHome, snapshots)
        }
    }
}
