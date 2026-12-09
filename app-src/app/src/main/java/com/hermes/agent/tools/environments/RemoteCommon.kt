package com.hermes.agent.tools.environments

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Non-local terminal backends (docker, ssh, singularity, cloud SDKs) ke shared helpers.
 *
 * Asal roop: `tools/environments/remote_common.py`.
 *
 * Android badlav:
 * - `loadHermesEnvVars` asal me `hermes_cli.config.load_env()` padhta hai (profile `.env`);
 *   yaha [HermesEnvLoader] interface hai — app apne filesDir wale `.env` se bharta hai.
 * - `resolvePassthroughEnv` ke dynamic imports (env_passthrough, secret_scope) injectable
 *   parameters hain — asal default (khali allowlist, multiplex band) wahi hai.
 * - `runCapture` ka timeout Python `subprocess.TimeoutExpired` jaisa [ProcessTimeoutException] hai.
 */

fun interface HermesEnvLoader {
    fun load(): Map<String, String>
}

/** `~/.hermes/.env` jaisi file se KEY=VALUE padho (toota `.env` kabhi fail nahi karta). */
class DotEnvFileLoader(private val envFile: File?) : HermesEnvLoader {
    override fun load(): Map<String, String> {
        val file = envFile ?: return emptyMap()
        return try {
            val out = mutableMapOf<String, String>()
            for (raw in file.readLines()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                var value = line.substring(eq + 1).trim()
                if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length - 1)
                } else if (value.length >= 2 && value.startsWith("'") && value.endsWith("'")) {
                    value = value.substring(1, value.length - 1)
                }
                out[line.substring(0, eq).trim()] = value
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }
}

/** `subprocess.TimeoutExpired` ka Kotlin roop. */
class ProcessTimeoutException(cmd: List<String>, timeoutSeconds: Double) :
    RuntimeException("Command '${cmd.joinToString(" ")}' timed out after $timeoutSeconds seconds")

/** `subprocess.run` ka capture-nateeja (text mode, UTF-8/replace, stdin band). */
data class CapturedProcess(val returncode: Int, val stdout: String, val stderr: String)

/**
 * Values to forward into a remote shell + scoped names jo waha unset karne hain.
 *
 * Implicit passthrough (skill `required_environment_variables` + `terminal.env_passthrough`)
 * Hermes internal-secret check aur provider-credential blocklist se filter hota hai;
 * `explicitForward` entries operator opt-in hain — dono se bypass karte hain.
 */
fun resolvePassthroughEnv(
    explicitForward: Iterable<String> = emptyList(),
    hermesEnvLoader: HermesEnvLoader? = null,
    passthroughKeys: Set<String> = emptySet(),
    multiplexActive: Boolean = false,
    isGlobalEnv: (String) -> Boolean = { false },
    resolvePassthroughValue: ((String, String?) -> String?)? = null,
    envPolicy: EnvPolicy = EnvPolicy(),
    processEnv: Map<String, String> = System.getenv(),
): Pair<Map<String, String>, Set<String>> {
    val implicitForward = passthroughKeys.filter { !isHermesInternalSecret(it) }.toSet()
    val forwardKeys = explicitForward.toSet() + implicitForward.filter { !envPolicy.isProviderEnvBlocklisted(it) }
    val hermesEnv = if (forwardKeys.isNotEmpty()) (hermesEnvLoader?.load() ?: emptyMap()) else emptyMap()
    val execEnv = mutableMapOf<String, String>()
    val unsetNames = mutableSetOf<String>()
    for (key in forwardKeys.sorted()) {
        var value: String? = processEnv[key]?.ifEmpty { null } ?: hermesEnv[key]
        if (resolvePassthroughValue != null) {
            value = resolvePassthroughValue(key, value)
        }
        if (value != null) {
            execEnv[key] = value
        } else if (multiplexActive && !isGlobalEnv(key) && SHELL_ENV_NAME_RE.matches(key)) {
            unsetNames.add(key)
        }
    }
    return execEnv to unsetNames
}

/** `cmdString` ke aage profile-scoped names ka `unset` jodo jo remote shell ko nahi dikhne chahiye. */
fun prependUnset(cmdString: String, names: Iterable<String>): String {
    val sorted = names.sorted()
    if (sorted.isEmpty()) return cmdString
    return "unset ${sorted.joinToString(" ") { shellQuote(it) }} 2>/dev/null || true\n$cmdString"
}

/**
 * Docker/SSH CLIENT subprocess ka env: forwarded values yaha travel karti hain
 * (owner-readable /proc/<pid>/environ) jabki argv me sirf naam hote hain.
 * `null` = inherit jab kuch add nahi karna.
 */
fun clientEnvWith(values: Map<String, String>): Map<String, String>? {
    if (values.isEmpty()) return null
    val merged = System.getenv().toMutableMap()
    merged.putAll(values)
    return merged
}

/**
 * Backend-standard capture settings ke saath subprocess chalao: text mode, UTF-8/replace,
 * stdin band (DEVNULL) taaki unexpectedly prompt karne wala CLI agent ko hang na kare.
 */
fun runCapture(
    cmd: List<String>,
    timeoutSeconds: Double,
    check: Boolean = false,
    env: Map<String, String>? = null,
    transport: ProcessTransport = DefaultProcessTransport,
): CapturedProcess {
    return transport.runCapture(cmd, timeoutSeconds, check, env)
}

/** `bash [-l] -c <cmd>` argv tail — har spawn-per-call backend yahi use karta hai. */
fun bashArgv(cmdString: String, login: Boolean = false): List<String> =
    if (login) listOf("bash", "-l", "-c", cmdString) else listOf("bash", "-c", cmdString)

/** Optional SDK ka lazy-install (Android par pm extra nahi — hamesha unsupported). */
fun ensureLazyDep(extra: String): Nothing =
    throw UnsupportedOperationException("Lazy-install of pm extra '$extra' is not available on Android")

/**
 * Process spawn ka seam — test/fake transport isi se badla jata hai.
 * Default: seedha `ProcessBuilder` (Android par bhi chalta hai).
 */
interface ProcessTransport {
    fun runCapture(cmd: List<String>, timeoutSeconds: Double, check: Boolean, env: Map<String, String>?): CapturedProcess
    fun popenBash(cmd: List<String>, stdinData: String?, env: Map<String, String>?): EnvProcessHandle
}

object DefaultProcessTransport : ProcessTransport {
    override fun runCapture(
        cmd: List<String>,
        timeoutSeconds: Double,
        check: Boolean,
        env: Map<String, String>?,
    ): CapturedProcess {
        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(false)
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        if (env != null) {
            pb.environment().clear()
            pb.environment().putAll(env)
        }
        val proc = pb.start()
        // Dono streams ek saath drain karo (communicate() jaisa) — warna bada
        // output pipe bhar kar child ko hang kar deta hai.
        val stdoutBytes = java.io.ByteArrayOutputStream()
        val stderrBytes = java.io.ByteArrayOutputStream()
        val outThread = Thread { try { proc.inputStream.copyTo(stdoutBytes) } catch (_: Exception) {} }
        val errThread = Thread { try { proc.errorStream.copyTo(stderrBytes) } catch (_: Exception) {} }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()
        val finished = proc.waitFor((timeoutSeconds * 1000).toLong(), TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            proc.waitFor(5, TimeUnit.SECONDS)
            throw ProcessTimeoutException(cmd, timeoutSeconds)
        }
        outThread.join(2000)
        errThread.join(2000)
        val stdout = stdoutBytes.toByteArray().toString(Charsets.UTF_8)
        val stderr = stderrBytes.toByteArray().toString(Charsets.UTF_8)
        val rc = proc.exitValue()
        if (check && rc != 0) throw RuntimeException("Command '${cmd.joinToString(" ")}' returned non-zero exit status $rc.")
        return CapturedProcess(rc, stdout, stderr)
    }

    override fun popenBash(cmd: List<String>, stdinData: String?, env: Map<String, String>?): EnvProcessHandle {
        return popenBashInternal(cmd, stdinData, env)
    }
}
