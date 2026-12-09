package com.hermes.agent.memory.byterover

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * `brv` CLI ka client — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/byterover/__init__.py` ke
 * `_resolve_brv_path()` + `_run_brv()` + `_brv_child_env()` —
 * ByteRover ka asal raasta HTTP API NAHI hai: provider `brv`
 * binary ko subprocess ki tarah chalata hai (`query` /
 * `curate` / `status` subcommands), kaam ki jagah
 * `$HERMES_HOME/byterover/` hai, aur cloud sync ki chaabi
 * `BRV_API_KEY` child ke environment se jati hai (chaabi ho
 * toh; local-first roop me woh optional hai). Android roop
 * hu-ba-hu wahi hai — teenon operations ke arg roop, timeout
 * aur natije ki shakal asal jaise.
 *
 * Chaabi sirf [apiKeySupplier] se aati hai (HermesApp use
 * ProviderKeyStore ke Keystore-encrypted hisse se jodta hai);
 * yaha koi key kabhi likhi nahi jati, aur key na ho toh sirf
 * env wala hissa chhut jata hai — asal bhi yahi karta hai.
 */
class BrvCliClient(
    private val homeDir: File?,
    private val apiKeySupplier: () -> String?
) {

    /** Ek brv call ka natija — asal `_run_brv` ke dict ka roop. */
    data class BrvResult(
        val success: Boolean,
        val output: String = "",
        val error: String = ""
    )

    /**
     * brv binary dhoondho — asal `_resolve_brv_path`: PATH par
     * pehle, phir jaani-hui jaghen (`~/.brv-cli/bin/brv`,
     * `/usr/local/bin/brv`, `~/.npm-global/bin/brv`; Android
     * par "home" app ka filesDir hai). Resolution ek baar
     * hokar process-bhar cache rehta hai (asal bhi module
     * global cache rakhta hai); binary gayab nikle toh cache
     * saaf hokar agli call dobara dhoondhti hai.
     */
    fun resolveBrvPath(): String? {
        synchronized(RESOLUTION_LOCK) {
            if (resolutionDone) return cachedBrvPath
        }
        val found = searchBrvBinary()
        synchronized(RESOLUTION_LOCK) {
            if (!resolutionDone) {
                cachedBrvPath = found
                resolutionDone = true
            }
            return cachedBrvPath
        }
    }

    /** Cache bhul jao — binary gayab hone par (asal bhi yahi karta hai). */
    private fun resetBrvCache() {
        synchronized(RESOLUTION_LOCK) {
            resolutionDone = false
            cachedBrvPath = null
        }
    }

    private fun searchBrvBinary(): String? {
        val pathEnv = try {
            System.getenv("PATH") ?: ""
        } catch (e: Exception) {
            ""
        }
        for (dir in pathEnv.split(File.pathSeparator)) {
            if (dir.isBlank()) continue
            val candidate = File(dir, BRV_BINARY_NAME)
            if (isExecutableFile(candidate)) return candidate.absolutePath
        }
        val home = homeDir
        val candidates = ArrayList<File>()
        if (home != null) {
            candidates += File(home, ".brv-cli/bin/brv")
        }
        candidates += File("/usr/local/bin/brv")
        if (home != null) {
            candidates += File(home, ".npm-global/bin/brv")
        }
        for (candidate in candidates) {
            if (isExecutableFile(candidate)) return candidate.absolutePath
        }
        return null
    }

    private fun isExecutableFile(file: File): Boolean = try {
        file.isFile && file.canExecute()
    } catch (e: Exception) {
        false
    }

    /**
     * brv chalao — asal `_run_brv`: cwd banti hai (mkdirs),
     * stdin band (asal DEVNULL), timeout par saaf galti,
     * returncode 0 par stdout (trimmed) warna stderr → stdout
     * → "brv exited N" ke kram me galti.
     */
    fun run(args: List<String>, timeoutSeconds: Int, cwd: File?): BrvResult {
        val brvPath = resolveBrvPath()
            ?: return BrvResult(
                success = false,
                error = "brv CLI not found. Install: npm install -g byterover-cli"
            )
        val effectiveCwd = cwd ?: homeDir?.let { File(it, BYTEROVER_DIR_NAME) }
            ?: return BrvResult(success = false, error = "brv working directory unavailable")
        try {
            effectiveCwd.mkdirs()
        } catch (e: Exception) {
            // cwd na bane toh ProcessBuilder khud galti dega; asal bhi aage badhta hai.
        }
        val builder = ProcessBuilder(ArrayList<String>().apply {
            add(brvPath)
            addAll(args)
        })
        builder.directory(effectiveCwd)
        val env = builder.environment()
        // Asal _brv_child_env: is profile ki apni BRV_API_KEY ho
        // toh wahi child ko do; na ho toh env vaise ka vaisa
        // (Android app ke process env me BRV_ residue hota hi
        // nahi, isliye launch-profile saafai wala hissa yaha
        // lagu nahi hota).
        val apiKey = try {
            apiKeySupplier()
        } catch (e: Exception) {
            null
        }
        if (!apiKey.isNullOrBlank()) {
            env["BRV_API_KEY"] = apiKey
        }
        val parentDir = File(brvPath).parent
        if (!parentDir.isNullOrBlank()) {
            env["PATH"] = parentDir + File.pathSeparator + (env["PATH"] ?: "")
        }
        val process = try {
            builder.start()
        } catch (e: IOException) {
            if (isMissingBinaryError(e)) {
                resetBrvCache()
                return BrvResult(success = false, error = "brv CLI not found")
            }
            return BrvResult(success = false, error = e.message ?: "brv failed to start")
        } catch (e: Exception) {
            return BrvResult(success = false, error = e.message ?: "brv failed to start")
        }
        // stdin band — asal DEVNULL ka roop (bacha kuch padhne
        // ki koshish kare toh EOF mile, latke nahi).
        try {
            process.outputStream.close()
        } catch (e: Exception) {
            // Band na ho toh bhi aage — natija output se banta hai.
        }
        var outBytes = ByteArray(0)
        var errBytes = ByteArray(0)
        val outReader = thread(start = true, isDaemon = true, name = "brv-stdout") {
            outBytes = try {
                process.inputStream.readBytes()
            } catch (e: Exception) {
                ByteArray(0)
            }
        }
        val errReader = thread(start = true, isDaemon = true, name = "brv-stderr") {
            errBytes = try {
                process.errorStream.readBytes()
            } catch (e: Exception) {
                ByteArray(0)
            }
        }
        val finished = try {
            process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            try {
                process.destroyForcibly()
            } catch (e: Exception) {
                // Mar gaya hoga — timeout wali galti hi asal jawab hai.
            }
            return BrvResult(
                success = false,
                error = "brv timed out after ${timeoutSeconds}s"
            )
        }
        try {
            outReader.join(READER_JOIN_MS)
            errReader.join(READER_JOIN_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val stdout = String(outBytes, Charsets.UTF_8).trim()
        val stderr = String(errBytes, Charsets.UTF_8).trim()
        val exitCode = try {
            process.exitValue()
        } catch (e: Exception) {
            -1
        }
        if (exitCode == 0) {
            return BrvResult(success = true, output = stdout)
        }
        val errorText = if (stderr.isNotEmpty()) {
            stderr
        } else if (stdout.isNotEmpty()) {
            stdout
        } else {
            "brv exited $exitCode"
        }
        return BrvResult(success = false, error = errorText)
    }

    /** `brv query -- <query>` — query kata hua 5000 akshar tak (asal _query). */
    fun query(query: String, cwd: File?): BrvResult =
        run(listOf("query", "--", query.trim().take(MAX_QUERY_CHARS)), QUERY_TIMEOUT_SECONDS, cwd)

    /** `brv curate -- <content>` — LLM processing ki wajah se lamba timeout (asal _curate). */
    fun curate(content: String, cwd: File?): BrvResult =
        run(listOf("curate", "--", content), CURATE_TIMEOUT_SECONDS, cwd)

    /** `brv status` — 15s timeout (asal _TOOLS ki status entry). */
    fun status(cwd: File?): BrvResult =
        run(listOf("status"), STATUS_TIMEOUT_SECONDS, cwd)

    private fun isMissingBinaryError(e: IOException): Boolean {
        val message = e.message ?: return false
        return message.contains("error=2") ||
            message.contains("No such file or directory")
    }

    companion object {
        /** Binary ka naam (asal `brv`). */
        const val BRV_BINARY_NAME: String = "brv"

        /** Hermes home ke andar ByteRover ki kaam-jagah (asal `_get_brv_cwd`). */
        const val BYTEROVER_DIR_NAME: String = "byterover"

        /** Asal _QUERY_TIMEOUT. */
        const val QUERY_TIMEOUT_SECONDS: Int = 10

        /** Asal _CURATE_TIMEOUT. */
        const val CURATE_TIMEOUT_SECONDS: Int = 120

        /** Asal _TOOLS["brv_status"] ka timeout. */
        const val STATUS_TIMEOUT_SECONDS: Int = 15

        /** Asal _query ki 5000-akshar katauti. */
        const val MAX_QUERY_CHARS: Int = 5000

        private const val READER_JOIN_MS: Long = 2000

        // Resolution cache — asal module-level `_cached_brv_path`
        // + lock ka roop: null path + done=false = abhi tak
        // dhoondha nahi; done=true + path=null = dhoondh kar
        // nahi mila.
        private val RESOLUTION_LOCK = Any()

        @Volatile
        private var resolutionDone: Boolean = false

        @Volatile
        private var cachedBrvPath: String? = null
    }
}
