package com.hermes.agent.tools.environments

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Terminal backend ke andar long-lived stdio process.
 *
 * Asal roop: `tools/environments/streams.py`.
 *
 * `BaseEnvironment.execute` request/response hai: output capture karke lautata hai.
 * Desktop ko teen cheezein chahiye jo woh nahi hain: RFB byte stream, MCP-over-stdio
 * server, aur agent-browser invocations jinka daemon call se zyada jeeye. Teenon
 * "spawn argv in the sandbox, keep stdin/stdout as pipes" hain. Har spawn-per-call
 * backend ka ek local argv prefix hota hai jo exactly yahi deta hai.
 *
 * Android note: Docker/Singularity arms tab aayenge jab woh backends port ho
 * (abhi sirf SSH arm hai); SDK backends (Modal, Daytona, Vercel) ka koi argv
 * prefix nahi hota — `execPrefix` waha null lautata hai.
 */

/**
 * Local argv jo apna remainder [env] ke andar chalaye, ya null jab backend
 * ke paas aisa prefix na ho. `user` sandbox-side account chunta hai (sirf docker;
 * ssh configured login se chalta hai). `interactive` stdin khula rakhta hai.
 */
fun execPrefix(env: BaseEnvironment, user: String? = null, interactive: Boolean = true): List<String>? {
    if (env is SshEnvironment) {
        return env.buildSshCommand()
    }
    // Docker/Singularity arms unke backends ke saath aayenge.
    return null
}

fun supportsStreams(env: BaseEnvironment): Boolean = execPrefix(env, interactive = true) != null

/**
 * [prefix] + ek `bash -c` jo [env] export karke [argv] exec kare.
 * `shellJoined` clients (OpenSSH words ko spaces se jod kar dobara split karta hai)
 * ko poora `bash -c '<script>'` EK quoted word ke roop me milta hai.
 */
fun remoteArgv(
    prefix: List<String>,
    argv: List<String>,
    env: Map<String, String>? = null,
    shellJoined: Boolean = false,
): List<String> {
    val exports = (env ?: emptyMap()).entries.joinToString(" ") { (k, v) -> "export $k=${shellQuote(v)};" }
    val script = "$exports exec ${argv.joinToString(" ") { shellQuote(it) }}"
    if (shellJoined) {
        return prefix + shellJoin(listOf("bash", "-c", script))
    }
    return prefix + listOf("bash", "-c", script)
}

fun shellJoined(env: BaseEnvironment): Boolean = env is SshEnvironment

/**
 * Poora local argv jo [argv] ko [env] ke andar chalaye, [childEnv] export karke,
 * us backend ke liye quoted; backend ke paas exec prefix na ho toh null.
 */
fun remoteCommand(
    env: BaseEnvironment,
    argv: List<String>,
    childEnv: Map<String, String>? = null,
    user: String? = null,
    interactive: Boolean = true,
): List<String>? {
    val prefix = execPrefix(env, user = user, interactive = interactive) ?: return null
    return remoteArgv(prefix, argv, env = childEnv, shellJoined = shellJoined(env))
}

/** [argv] ko [env] ke andar spawn karo — stdin/stdout pipes ke roop me (bytes). */
fun openStream(
    env: BaseEnvironment,
    argv: List<String>,
    childEnv: Map<String, String>? = null,
    user: String? = null,
    redirectErrorToNull: Boolean = true,
): Process {
    val command = remoteCommand(env, argv, childEnv = childEnv, user = user, interactive = true)
        ?: throw RuntimeException("${env.javaClass.simpleName} cannot host a long-lived stdio stream")
    val pb = ProcessBuilder(command)
    pb.redirectInput(ProcessBuilder.Redirect.PIPE)
    pb.redirectOutput(ProcessBuilder.Redirect.PIPE)
    if (redirectErrorToNull) {
        pb.redirectError(ProcessBuilder.Redirect.from(File("/dev/null")))
    }
    return pb.start()
}

/** Ek chhota command [env] ke andar — captured bytes output ke saath (probes). */
data class StreamRunResult(val returncode: Int, val stdout: ByteArray, val stderr: ByteArray)

fun runIn(
    env: BaseEnvironment,
    argv: List<String>,
    childEnv: Map<String, String>? = null,
    user: String? = null,
    timeoutSeconds: Double = 30.0,
    stdin: ByteArray? = null,
): StreamRunResult {
    val command = remoteCommand(env, argv, childEnv = childEnv, user = user, interactive = stdin != null)
        ?: throw RuntimeException("${env.javaClass.simpleName} cannot exec argv")
    val pb = ProcessBuilder(command)
    pb.redirectInput(if (stdin != null) ProcessBuilder.Redirect.PIPE else ProcessBuilder.Redirect.from(File("/dev/null")))
    val proc = pb.start()
    val stdoutBytes = java.io.ByteArrayOutputStream()
    val stderrBytes = java.io.ByteArrayOutputStream()
    val outThread = Thread { try { proc.inputStream.copyTo(stdoutBytes) } catch (_: Exception) {} }
    val errThread = Thread { try { proc.errorStream.copyTo(stderrBytes) } catch (_: Exception) {} }
    outThread.isDaemon = true
    errThread.isDaemon = true
    outThread.start()
    errThread.start()
    if (stdin != null) {
        try {
            proc.outputStream.write(stdin)
            proc.outputStream.flush()
        } catch (_: Exception) {
        } finally {
            try {
                proc.outputStream.close()
            } catch (_: Exception) {
            }
        }
    }
    val finished = proc.waitFor((timeoutSeconds * 1000).toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
    if (!finished) {
        proc.destroyForcibly()
        proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        throw ProcessTimeoutException(command, timeoutSeconds)
    }
    outThread.join(2000)
    errThread.join(2000)
    return StreamRunResult(proc.exitValue(), stdoutBytes.toByteArray(), stderrBytes.toByteArray())
}

// ── TCP port forwarding through the exec stream ──────────────────────────────
// Sandbox ke loopback ports (Chromium CDP endpoint, dev server) gateway host se
// unreachable hote hain. Har accepted connection ko ONE exec stream par chalne
// wale chhote relay ke upar proxy kiya jata hai — har backend par chalta hai
// jo exec kar sakta hai.

const val TCP_RELAY: String =
    "import os,socket,sys,threading\n" +
        "s=socket.create_connection((sys.argv[1],int(sys.argv[2])))\n" +
        "def up():\n" +
        "  while True:\n" +
        "    d=os.read(0,65536)\n" +
        "    if not d: break\n" +
        "    s.sendall(d)\n" +
        "  s.shutdown(socket.SHUT_WR)\n" +
        "threading.Thread(target=up,daemon=True).start()\n" +
        "while True:\n" +
        "  d=s.recv(65536)\n" +
        "  if not d: break\n" +
        "  os.write(1,d)\n"

private val forwardsLock = Any()
private val forwards = mutableMapOf<Triple<Int, String, Int>, PortForward>()

/** Local `127.0.0.1:<local_port>` jiski connections [env] ke andar `remote_host:remote_port` par land karein. */
class PortForward(
    private val env: BaseEnvironment,
    private val remoteHost: String,
    private val remotePort: Int,
    private val user: String?,
) {
    private val server: ServerSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val localPort: Int = server.localPort
    @Volatile private var closed: Boolean = false

    init {
        val acceptThread = Thread { acceptLoop() }
        acceptThread.isDaemon = true
        acceptThread.name = "port-forward-$localPort"
        acceptThread.start()
    }

    private fun acceptLoop() {
        while (!closed) {
            try {
                val conn = server.accept()
                val t = Thread { serve(conn) }
                t.isDaemon = true
                t.start()
            } catch (_: Exception) {
                return
            }
        }
    }

    private fun serve(conn: Socket) {
        val proc: Process = try {
            openStream(env, listOf("python3", "-c", TCP_RELAY, remoteHost, remotePort.toString()), user = user)
        } catch (_: Exception) {
            try {
                conn.close()
            } catch (_: Exception) {
            }
            return
        }
        val toRemote = Thread {
            try {
                val buf = ByteArray(65536)
                val input = conn.getInputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    proc.outputStream.write(buf, 0, n)
                    proc.outputStream.flush()
                }
            } catch (_: Exception) {
            } finally {
                try {
                    proc.outputStream.close()
                } catch (_: Exception) {
                }
            }
        }
        toRemote.isDaemon = true
        toRemote.start()
        try {
            val buf = ByteArray(65536)
            while (true) {
                val n = proc.inputStream.read(buf)
                if (n <= 0) break
                conn.getOutputStream().write(buf, 0, n)
                conn.getOutputStream().flush()
            }
        } catch (_: Exception) {
        } finally {
            try {
                conn.close()
            } catch (_: Exception) {
            } finally {
                proc.destroy()
            }
        }
    }

    fun close() {
        closed = true
        try {
            server.close()
        } catch (_: Exception) {
        }
    }

    fun isClosed(): Boolean = closed
}

/**
 * Local port (127.0.0.1) jo [env] ke andar `remote_host:remote_port` tak pahunche;
 * ek (env, host, port) par ek hi listener process lifetime ke liye rehta hai.
 */
fun forwardPort(env: BaseEnvironment, remotePort: Int, remoteHost: String = "127.0.0.1", user: String? = null): Int {
    val key = Triple(System.identityHashCode(env), remoteHost, remotePort)
    synchronized(forwardsLock) {
        val existing = forwards[key]
        if (existing == null || existing.isClosed()) {
            forwards[key] = PortForward(env, remoteHost, remotePort, user)
        }
        return forwards[key]!!.localPort
    }
}
