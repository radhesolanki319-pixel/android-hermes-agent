package com.hermes.agent.tools.environments

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Process-handle plumbing — asal roop: `tools/environments/base_output.py`
 * (+ `tools/tool_output_truncate.py` ka head/tail algorithm).
 *
 * Android badlav:
 * - `select()`/Windows drain ki jagah `InputStream.available()` + 100ms poll hai
 *   (wahi ~300ms post-exit idle bound).
 * - Spill file 0600 perms ke saath khulti hai (`Files.setPosixFilePermissions`).
 * - `java.lang.ProcessHandle` se PID milta hai (API 26+); is file ka apna
 *   handle interface [EnvProcessHandle] hai (naam takraav se bachne ke liye).
 */

/** Sentinel capacity — collector kabhi evict nahi karta (bounded/unbounded ek hi path). */
const val UNBOUNDED_CAPTURE_CHARS: Long = Long.MAX_VALUE

/** Spill file ki hard ceiling (disk ko runaway output se bachati hai). */
const val SPILL_CAP_CHARS: Int = 5_000_000

/** Spill file ki umar — 7 din se purani spills prune hoti hain. */
const val SPILL_MAX_AGE_SECONDS: Long = 7 * 86400

const val HEAD_RATIO: Double = 0.4

fun truncationNotice(omitted: Int, total: Int, label: String = "OUTPUT", unit: String = "chars"): String =
    "\n\n... [$label TRUNCATED - ${"%,d".format(omitted)} $unit omitted out of ${"%,d".format(total)} total] ...\n\n"

/** `(head, tail)` character budgets — kul [budget] me se. */
fun headTailSplit(budget: Int): Pair<Int, Int> {
    val head = (budget * HEAD_RATIO).toInt()
    return head to (budget - head)
}

/** [text] fit ho toh waisa hi, warna head + notice + tail (notice upar se). */
fun truncateHeadTail(text: String, maxChars: Int, label: String = "OUTPUT"): String {
    if (text.length <= maxChars) return text
    val (head, tail) = headTailSplit(maxChars)
    val omitted = text.length - head - tail
    return text.substring(0, head) + truncationNotice(omitted, text.length, label = label) + text.substring(text.length - tail)
}

/** Bounded 40/60 head-tail window — spill set ho toh poora stream file me bhi tee hota hai. */
class BoundedOutputCollector(val maxChars: Long, private val spillPath: File? = null) {
    private val headLimit: Long = (maxChars * HEAD_RATIO).toLong()
    private val tailLimit: Long = maxChars - headLimit
    private val head = mutableListOf<String>()
    private val tail = ArrayDeque<String>()
    private var headChars: Long = 0
    private var tailChars: Long = 0
    private var totalChars: Long = 0
    private val lock = Any()
    private var spillStream: BufferedOutputStream? = null
    private var spillChars: Long = 0
    private var spillCapped: Boolean = false

    private fun maybeSpill(text: String) {
        if (spillPath == null || spillCapped) return
        try {
            if (spillStream == null) {
                spillPath.parentFile?.mkdirs()
                // Buffered (asal Python text-file jaisa): likha hua closeSpill()
                // tak disk par nahi dikhta — oracle usi ko pakadta hai.
                spillStream = BufferedOutputStream(FileOutputStream(spillPath, false))
                try {
                    Files.setPosixFilePermissions(spillPath.toPath(), PosixFilePermissions.fromString("rw-------"))
                } catch (_: Exception) {
                }
                val backlog = head.joinToString("") + tail.joinToString("")
                spillStream?.write(backlog.toByteArray(Charsets.UTF_8))
                spillChars = backlog.length.toLong()
            }
            val budget = SPILL_CAP_CHARS - spillChars
            if (budget <= 0 || text.length > budget) {
                spillStream?.write(text.substring(0, max(0, budget.toInt())).toByteArray(Charsets.UTF_8))
                spillStream?.write("\n... [spill capped at 5,000,000 chars] ...\n".toByteArray(Charsets.UTF_8))
                spillCapped = true
            } else {
                spillStream?.write(text.toByteArray(Charsets.UTF_8))
            }
            spillChars += text.length
        } catch (_: Exception) {
            spillCapped = true
        }
    }

    fun closeSpill(): String? {
        synchronized(lock) {
            if (spillStream == null) return null
            try {
                spillStream?.close()
            } catch (_: Exception) {
            }
            spillStream = null
            return spillPath?.absolutePath
        }
    }

    val bufferedChars: Long
        get() = synchronized(lock) { headChars + tailChars }

    val totalCharsValue: Long
        get() = synchronized(lock) { totalChars }

    fun append(text: String) {
        if (text.isEmpty()) return
        synchronized(lock) {
            val textLen = text.length.toLong()
            if (spillPath != null && (spillStream != null || totalChars + textLen > maxChars)) {
                maybeSpill(text)
            }
            totalChars += textLen
            var start = 0L
            if (headChars < headLimit) {
                val take = minOf(headLimit - headChars, textLen)
                if (take > 0) {
                    head.add(text.substring(0, take.toInt()))
                    headChars += take
                    start = take
                }
            }
            val remaining = textLen - start
            if (remaining <= 0 || tailLimit <= 0) return
            if (remaining >= tailLimit) {
                tail.clear()
                tail.addLast(text.substring((textLen - tailLimit).toInt()))
                tailChars = tailLimit
                return
            }
            val chunk = text.substring(start.toInt())
            tail.addLast(chunk)
            tailChars += chunk.length
            var excess = tailChars - tailLimit
            while (excess > 0) {
                val first = tail.first()
                if (first.length <= excess) {
                    tail.removeFirst()
                    tailChars -= first.length
                } else {
                    tail[0] = first.substring(excess.toInt())
                    tailChars -= excess
                }
                excess = tailChars - tailLimit
            }
        }
    }

    fun render(suffix: String = ""): String {
        synchronized(lock) {
            if (suffix.length >= maxChars) {
                return suffix.substring(suffix.length - maxChars.toInt())
            }
            val headStr = head.joinToString("")
            val tailStr = tail.joinToString("")
            val available = maxChars - suffix.length
            if (totalChars <= available) {
                return headStr + tailStr + suffix
            }
            var notice = ""
            for (i in 0 until 4) {
                val omitted = max(0L, totalChars - max(0L, available - notice.length))
                val updated = truncationNotice(omitted.toInt(), totalChars.toInt())
                if (updated == notice) break
                notice = updated
            }
            val contentBudget = max(0L, available - notice.length)
            val (headBudget, tailBudget) = headTailSplit(contentBudget.toInt())
            val renderedTail = if (tailBudget > 0) tailStr.takeLast(tailBudget) else ""
            return headStr.take(headBudget) + notice.take(available.toInt()) + renderedTail + suffix
        }
    }
}

/**
 * Ek `_wait_for_process` call ka collector. `boundedCapture` (sirf foreground terminal
 * path) retention ko `tool_output.max_bytes` par cap karta hai aur overflow ko
 * `$HERMES_HOME/cache/terminal-output` me spill karta hai.
 */
fun newOutputCollector(
    proc: EnvProcessHandle,
    boundedCapture: Boolean,
    hermesHome: File? = null,
    maxBytes: Int = 50_000,
): BoundedOutputCollector {
    if (!boundedCapture) {
        return BoundedOutputCollector(UNBOUNDED_CAPTURE_CHARS)
    }
    var spillPath: File? = null
    try {
        val home = hermesHome
        if (home != null) {
            val spillDir = File(home, "cache/terminal-output")
            val pid = try {
                android.os.Process.myPid().toLong()
            } catch (_: Exception) {
                0L
            }
            spillPath = File(spillDir, "out-${System.currentTimeMillis() / 1000}-$pid-${(System.identityHashCode(proc) and 0xffff).toString(16)}.log")
            if (spillDir.isDirectory) {
                val cutoff = System.currentTimeMillis() - SPILL_MAX_AGE_SECONDS * 1000
                for (old in spillDir.listFiles { f -> f.name.startsWith("out-") && f.name.endsWith(".log") } ?: emptyArray()) {
                    try {
                        if (old.lastModified() < cutoff) old.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    } catch (_: Exception) {
        spillPath = null
    }
    return BoundedOutputCollector(maxBytes.toLong(), spillPath = spillPath)
}

/** Wait-nateeja banao; overflow hua ho toh spill metadata jodo. */
fun finalizeWaitResult(collector: BoundedOutputCollector, rendered: String, returncode: Int?): Map<String, Any?> {
    val result = mutableMapOf<String, Any?>("output" to rendered, "returncode" to returncode)
    val spill = collector.closeSpill()
    if (spill != null) {
        result["output_total_chars"] = collector.totalCharsValue
        result["full_output_path"] = spill
    }
    return result
}

/** Duck type jo har backend ka `_run_bash()` lautata hai. */
interface EnvProcessHandle {
    fun poll(): Int?
    fun kill()
    fun wait(timeoutMs: Long?): Int
    val stdout: InputStream?
    /** Alag stderr stream (null jab stderr stdout me merged ho). */
    val stderr: InputStream?
        get() = null
    val returncode: Int?
    val pid: Long?
    var stdinErrors: MutableList<Throwable>
    var stdinThread: Thread?
}

/** `java.lang.Process` ke upar [EnvProcessHandle]. */
class PopenProcessHandle(
    private val proc: Process,
    private val mergeStderr: Boolean = true,
) : EnvProcessHandle, StdinWritable {
    override var stdinErrors: MutableList<Throwable> = mutableListOf()
    override var stdinThread: Thread? = null

    override val stderr: InputStream?
        get() = if (mergeStderr) {
            null
        } else {
            try {
                proc.errorStream
            } catch (_: Exception) {
                null
            }
        }

    override fun writeStdin(raw: ByteArray) {
        proc.outputStream.write(raw)
        proc.outputStream.flush()
    }

    override fun closeStdin() {
        proc.outputStream.close()
    }

    override fun poll(): Int? = if (proc.isAlive) null else proc.exitValue()
    override fun kill() {
        try {
            proc.destroyForcibly()
        } catch (_: Exception) {
        }
    }

    override fun wait(timeoutMs: Long?): Int {
        if (timeoutMs == null) {
            proc.waitFor()
        } else {
            proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }
        return proc.exitValue()
    }

    override val stdout: InputStream?
        get() = try {
            proc.inputStream
        } catch (_: Exception) {
            null
        }
    override val returncode: Int?
        get() = if (proc.isAlive) null else proc.exitValue()
    override val pid: Long?
        get() = try {
            // Process.pid() compile-time par Android ke stub me nahi milta,
            // isliye reflection se — API 26+ runtime par maujood hai
            // (ProcessRegistry.kt wala established pattern).
            Process::class.java.getMethod("pid").invoke(proc) as? Long
        } catch (_: Exception) {
            null
        }
}

/**
 * SDK backends (Modal, Daytona) ke liye adapter — koi asal subprocess nahi:
 * blocking `execFn() -> (output, exit_code)` background thread par chalti hai.
 */
class ThreadedProcessHandle(
    execFn: () -> Pair<String, Int>,
    private val cancelFn: (() -> Unit)? = null,
) : EnvProcessHandle {
    override var stdinErrors: MutableList<Throwable> = mutableListOf()
    override var stdinThread: Thread? = null

    private val done = CountDownLatch(1)
    @Volatile private var returncodeValue: Int? = null
    private val pipeIn: PipedInputStream
    private val pipeOut: PipedOutputStream

    init {
        pipeOut = PipedOutputStream()
        pipeIn = PipedInputStream(pipeOut)
        val worker = Thread {
            try {
                val (output, exitCode) = execFn()
                returncodeValue = exitCode
                try {
                    val text = output.removePrefix("\uFEFF")
                    pipeOut.write(text.toByteArray(Charsets.UTF_8))
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
                returncodeValue = 1
            } finally {
                try {
                    pipeOut.close()
                } catch (_: Exception) {
                }
                done.countDown()
            }
        }
        worker.isDaemon = true
        worker.start()
    }

    override val stdout: InputStream?
        get() = pipeIn
    override val returncode: Int?
        get() = returncodeValue
    override val pid: Long? = null

    override fun poll(): Int? = if (done.count == 0L) returncodeValue else null

    override fun kill() {
        try {
            cancelFn?.invoke()
        } catch (_: Exception) {
        }
    }

    override fun wait(timeoutMs: Long?): Int {
        if (timeoutMs == null) done.await() else done.await(timeoutMs, TimeUnit.MILLISECONDS)
        return returncodeValue ?: 1
    }
}

/** Handle jisme stdin likha ja sakta hai (sirf [PopenProcessHandle] abhi). */
interface StdinWritable {
    fun writeStdin(raw: ByteArray)
    fun closeStdin()
}

/** [data] ko proc.stdin par daemon thread se likho (pipe-buffer deadlock se bacho). */
fun pipeStdin(proc: EnvProcessHandle, data: String) {
    val errors = mutableListOf<Throwable>()
    proc.stdinErrors = errors
    val thread = Thread {
        try {
            val raw: ByteArray = try {
                val encoder = Charsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                val bytes = encoder.encode(CharBuffer.wrap(data))
                val out = ByteArray(bytes.remaining())
                bytes.get(out)
                out
            } catch (e: Exception) {
                errors.add(e)
                data.toByteArray(Charsets.UTF_8)
            }
            (proc as? StdinWritable)?.writeStdin(raw)
                ?: errors.add(RuntimeException("process stdin unavailable"))
        } catch (_: Exception) {
            // Child ne stdin jaldi band kar di — normal.
        } finally {
            try {
                (proc as? StdinWritable)?.closeStdin()
            } catch (_: Exception) {
            }
        }
    }
    thread.isDaemon = true
    proc.stdinThread = thread
    thread.start()
}

/** Standard stdout/stderr/stdin setup ke saath subprocess spawn karo. */
fun popenBashInternal(
    cmd: List<String>,
    stdinData: String?,
    env: Map<String, String>? = null,
    mergeStderr: Boolean = true,
): EnvProcessHandle {
    val pb = ProcessBuilder(cmd)
    pb.redirectErrorStream(mergeStderr)
    pb.redirectInput(
        if (stdinData != null) ProcessBuilder.Redirect.PIPE else ProcessBuilder.Redirect.from(File("/dev/null")),
    )
    if (env != null) {
        pb.environment().clear()
        pb.environment().putAll(env)
    }
    val proc = pb.start()
    val handle = PopenProcessHandle(proc, mergeStderr = mergeStderr)
    if (stdinData != null) {
        pipeStdin(handle, stdinData)
    }
    return handle
}

/**
 * `proc.stdout` ko [output] me drain karo jab tak EOF na aaye ya bash ke exit ke
 * ~300ms baad tak idle na rahe (background grandchild pipe pakde reh sakta hai).
 * 4096-byte chunks + incremental UTF-8 decoder (split multibyte sequences safe).
 */
fun drainStdout(proc: EnvProcessHandle, output: BoundedOutputCollector, stop: AtomicBoolean? = null) {
    val stream = proc.stdout ?: return
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    val buf = ByteArray(4096)
    var idleAfterExit = 0
    try {
        while (true) {
            if (stop?.get() == true) return
            val avail = try {
                stream.available()
            } catch (_: Exception) {
                return
            }
            if (avail > 0) {
                val n = try {
                    stream.read(buf, 0, minOf(avail, 4096))
                } catch (_: Exception) {
                    return
                }
                if (n <= 0) return // asli EOF
                val cb = CharBuffer.allocate(n * 2 + 16)
                decoder.decode(ByteBuffer.wrap(buf, 0, n), cb, false)
                cb.flip()
                if (cb.hasRemaining()) output.append(cb.toString())
                idleAfterExit = 0
            } else if (proc.poll() != null) {
                idleAfterExit++
                if (idleAfterExit >= 3) return
                Thread.sleep(100)
            } else {
                Thread.sleep(100)
            }
        }
    } catch (_: Exception) {
        // Band fd / toota stream: jo capture hua wahi rakho.
    } finally {
        try {
            val cb = CharBuffer.allocate(16)
            decoder.decode(ByteBuffer.allocate(0), cb, true)
            decoder.flush(cb)
            cb.flip()
            if (cb.hasRemaining()) output.append(cb.toString())
        } catch (_: Exception) {
        }
    }
}

/** Drain karne wala daemon thread shuru karo; [stop] use jaldi khatm karta hai. */
fun startDrainThread(proc: EnvProcessHandle, output: BoundedOutputCollector, stop: AtomicBoolean? = null): Thread {
    val thread = Thread { drainStdout(proc, output, stop) }
    thread.isDaemon = true
    thread.start()
    return thread
}
