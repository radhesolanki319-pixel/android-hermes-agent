package com.hermes.agent.tools.environments

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// ---------- JSON / emit ----------
fun j(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is Boolean -> JsonPrimitive(v)
    is Int -> JsonPrimitive(v)
    is Long -> JsonPrimitive(v)
    is Double -> JsonPrimitive(v)
    is String -> JsonPrimitive(v)
    is Pair<*, *> -> JsonArray(listOf(j(v.first), j(v.second)))
    is Triple<*, *, *> -> JsonArray(listOf(j(v.first), j(v.second), j(v.third)))
    is List<*> -> JsonArray(v.map { j(it) })
    is Array<*> -> JsonArray(v.map { j(it) })
    is Map<*, *> -> JsonObject(v.entries.associate { (k, vv) -> k.toString() to j(vv) })
    is ByteArray -> JsonPrimitive(Base64.getEncoder().encodeToString(v))
    else -> JsonPrimitive(v.toString())
}

fun emit(tag: String, v: Any?) {
    println("CASE|$tag|${Json.encodeToString(j(v))}")
}

/** Kotlin-only check (compare.py inhe ignore karta hai). */
fun kt(tag: String, v: Any?) {
    println("kt_$tag|${Json.encodeToString(j(v))}")
}

// ---------- normalization (oracle.py ke norm() jaisi) ----------
val SID_RE = Regex("(hermes-snap-|__HERMES_CWD_|HERMES_STDIN_|__HERMES_FETCH_)[0-9a-f]{12}")

fun norm(v: Any?, ctrlDir: String? = null): Any? = when (v) {
    is String -> {
        var t = SID_RE.replace(v) { it.groupValues[1] + "SID" }
        if (ctrlDir != null) t = t.replace(ctrlDir, "CTRL")
        t
    }
    is List<*> -> v.map { norm(it, ctrlDir) }
    is Map<*, *> -> v.entries.associate { (k, vv) -> k to norm(vv, ctrlDir) }
    else -> v
}

fun bname(path: String): String = File(path).name

// ---------- fakes ----------
class FakeHandle(
    stdoutText: String = "",
    private val rc: Int = 0,
    stderrBytes: ByteArray = byteArrayOf(),
    stdoutBytes: ByteArray? = null,
) : EnvProcessHandle, StdinWritable {
    override val stdout: java.io.InputStream? =
        ByteArrayInputStream(stdoutBytes ?: stdoutText.toByteArray(Charsets.UTF_8))
    override val stderr: java.io.InputStream? = ByteArrayInputStream(stderrBytes)
    override val returncode: Int? get() = rc
    override val pid: Long? = 4242L
    override var stdinErrors: MutableList<Throwable> = mutableListOf()
    override var stdinThread: Thread? = null
    val stdinSink = ByteArrayOutputStream()
    var killed = false
    override fun poll(): Int? = rc
    override fun kill() {
        killed = true
    }
    override fun wait(timeoutMs: Long?): Int = rc
    override fun writeStdin(raw: ByteArray) {
        stdinSink.write(raw)
    }
    override fun closeStdin() {}
}

/** oracle.py ke fake_popen_bash jaisa — command se markers nikaal kar canned stdout. */
fun fakePopenFn(cmd: List<String>, stdinData: String?, env: Map<String, String>?): EnvProcessHandle {
    val cmdText = cmd.lastOrNull() ?: ""
    val fetchM = Regex("__HERMES_FETCH_[0-9a-f]{12}__").find(cmdText)
    val cwdM = Regex("__HERMES_CWD_[0-9a-f]{12}__").find(cmdText)
    var out = ""
    if (fetchM != null) {
        out += fetchM.value + "\n" + Base64.getEncoder().encodeToString("hello file".toByteArray()) +
            "\n" + fetchM.value + "\n"
    } else if (cwdM != null) {
        out += "hello\n"
    }
    if (cwdM != null) {
        out += cwdM.value + "\n/root\n" + cwdM.value + "\n"
    }
    return FakeHandle(out, 0)
}

fun fakeRunCaptureFn(cmd: List<String>, timeout: Double): CapturedProcess {
    val text = cmd.joinToString(" ")
    return when {
        "echo 'SSH connection established'" in text -> CapturedProcess(0, "", "")
        "echo \$HOME" in text -> CapturedProcess(0, "/home/u\n", "")
        "mkdir" in text -> CapturedProcess(0, "", "")
        "tar cf -" in text -> CapturedProcess(0, "", "")
        else -> CapturedProcess(0, "", "")
    }
}

class FakeTransport(
    var sshAvailable: Boolean = true,
    var tarAvailableValue: Boolean = true,
    var runCaptureFn: (List<String>, Double) -> CapturedProcess = ::fakeRunCaptureFn,
    var popenFn: (List<String>, String?, Map<String, String>?) -> EnvProcessHandle = ::fakePopenFn,
    var runToFileFn: (List<String>, File, Double) -> CapturedProcess =
        { _, dest, _ -> CapturedProcess(0, "", "") },
) : SshTransport {
    val runCaptureRecord = mutableListOf<List<Any?>>()
    val popenRecord = mutableListOf<List<Any?>>()
    val bulkPopenRecord = mutableListOf<List<String>>()
    val runProcessRecord = mutableListOf<List<Any?>>()
    var bulkMode = false
    override fun isSshAvailable(): Boolean = sshAvailable
    override fun runCapture(cmd: List<String>, timeoutSeconds: Double, env: Map<String, String>?): CapturedProcess {
        runCaptureRecord.add(listOf(cmd, timeoutSeconds))
        return runCaptureFn(cmd, timeoutSeconds)
    }
    override fun runProcess(cmd: List<String>, timeoutSeconds: Double): CapturedProcess {
        runProcessRecord.add(listOf(cmd, timeoutSeconds))
        return CapturedProcess(0, "", "")
    }
    override fun popenBash(cmd: List<String>, stdinData: String?, env: Map<String, String>?): EnvProcessHandle {
        popenRecord.add(listOf(cmd, stdinData, env != null))
        return popenFn(cmd, stdinData, env)
    }
    override fun popenSplitStreams(cmd: List<String>, stdinData: String?, env: Map<String, String>?): EnvProcessHandle {
        bulkPopenRecord.add(cmd)
        return popenFn(cmd, stdinData, env)
    }
    override fun runToFile(cmd: List<String>, destFile: File, timeoutSeconds: Double, env: Map<String, String>?): CapturedProcess {
        return runToFileFn(cmd, destFile, timeoutSeconds)
    }
    override fun tarAvailable(): Boolean = tarAvailableValue
}

class FakePolicy(
    var passthrough: Set<String> = emptySet(),
    var multiplex: Boolean = false,
    var globalEnv: (String) -> Boolean = { false },
    var resolve: (String, String?) -> String? = { _, fb -> fb },
    var additional: Set<String> = emptySet(),
    var processEnvMap: Map<String, String> = System.getenv(),
) : PassthroughPolicy {
    override fun getAllPassthrough(): Set<String> = passthrough
    override fun isMultiplexActive(): Boolean = multiplex
    override fun isGlobalEnv(name: String): Boolean = globalEnv(name)
    override fun resolvePassthroughValue(name: String, fallback: String?): String? = resolve(name, fallback)
    override fun additionalProfileScopedPassthroughNames(): Set<String> = additional
    override fun processEnv(): Map<String, String> = processEnvMap
}

class FakeSudoSource(
    var configured: String = "",
    var cached: String = "",
    var interactive: Boolean = false,
    var hasCallback: Boolean = false,
    var delegated: Boolean = false,
    var singleQuery: Boolean = false,
    var gateway: Boolean = false,
    var homeDisplay: String = "~/.hermes",
) : SudoPasswordSource {
    val setCachedCalls = mutableListOf<String>()
    override fun configuredPassword(): String = configured
    override fun cachedPassword(): String = cached
    override fun setCachedPassword(password: String) {
        setCachedCalls.add(password)
        cached = password
    }
    override fun promptForPassword(command: String, timeoutSeconds: Int): String = ""
    override fun hasPasswordCallback(): Boolean = hasCallback
    override fun isInteractive(): Boolean = interactive
    override fun isDelegatedChild(): Boolean = delegated
    override fun isSingleQueryApprovalContext(): Boolean = singleQuery
    override fun isGatewaySession(): Boolean = gateway
    override fun hermesHomeDisplay(): String = homeDisplay
}

fun main() {
    // --- SessionEnv ---
    emit("sessionenv_cwd_marker", cwdMarker("abc123"))
    emit("sessionenv_cwd_marker_printf", cwdMarkerPrintf("__HERMES_CWD_abc__"))
    emit("sessionenv_export_dump", exportDumpExcludingSessionVars("\"\$__hermes_snap_tmp\"", listOf("FOO", "BAR")))
    emit("sessionenv_export_dump_empty", exportDumpExcludingSessionVars("\"\$__hermes_snap_tmp\"", emptyList()))
    emit("sessionenv_snapshot_bootstrap", snapshotBootstrapScript(
        quotedCwd = "'/home/u'", quotedSnap = "'/tmp/hermes-snap-abc.sh'",
        snapTmpTemplate = "'/tmp/hermes-snap-abc.sh.tmp.XXXXXXXXXX'",
        excludedNames = listOf("FOO"), cwdMarker = "__HERMES_CWD_abc__"))
    emit("sessionenv_save_restore", passthroughSaveRestore(listOf("FOO", "BAR")))
    emit("sessionenv_wrap_ready", wrapCommandScript(
        "echo hi", quotedCwd = "'/home/u'", quotedSnap = "'/tmp/hermes-snap-abc.sh'",
        snapTmpTemplate = "'/tmp/hermes-snap-abc.sh.tmp.XXXXXXXXXX'",
        cwdMarker = "__HERMES_CWD_abc__", snapshotReady = true, passthroughNames = listOf("FOO")))
    emit("sessionenv_wrap_not_ready", wrapCommandScript(
        "echo hi", quotedCwd = "'/home/u'", quotedSnap = "'/tmp/hermes-snap-abc.sh'",
        snapTmpTemplate = "'/tmp/hermes-snap-abc.sh.tmp.XXXXXXXXXX'",
        cwdMarker = "__HERMES_CWD_abc__", snapshotReady = false, passthroughNames = emptyList()))
    emit("sessionenv_wrap_quote", wrapCommandScript(
        "echo 'it' && ls", quotedCwd = "'/home/u'", quotedSnap = "'/tmp/hermes-snap-abc.sh'",
        snapTmpTemplate = "'/tmp/hermes-snap-abc.sh.tmp.XXXXXXXXXX'",
        cwdMarker = "__HERMES_CWD_abc__", snapshotReady = true, passthroughNames = emptyList()))
    emit("sessionenv_split_cwd", listOf(
        splitCwdMarker("hello\n__HERMES_CWD_abc__/root__HERMES_CWD_abc__\n", "__HERMES_CWD_abc__"),
        splitCwdMarker("no marker here", "__HERMES_CWD_abc__"),
        splitCwdMarker("__HERMES_CWD_abc____HERMES_CWD_abc__", "__HERMES_CWD_abc__"),
        splitCwdMarker("a\n__HERMES_CWD_abc__/a b/c__HERMES_CWD_abc__\nb", "__HERMES_CWD_abc__"),
    ))
    emit("sessionenv_shell_quote", listOf("simple", "with space", "it's", "", "a\$b", "a\"b", "safe-._:/", "a;b", "x\ny").map { shellQuote(it) })
    emit("sessionenv_shell_join", listOf(
        shellJoin(listOf("echo", "a b", "it's")), shellJoin(emptyList()), shellJoin(listOf("ls", "-la"))))

    // --- EnvPolicy ---
    val policy = EnvPolicy()
    emit("policy_internal_secret", listOf(
        "GATEWAY_RELAY_SECRET", "GATEWAY_RELAY_KEY", "GATEWAY_RELAY_TOKEN",
        "GATEWAY_RELAY_DISPLAY_NAME", "AUXILIARY_FOO_API_KEY", "AUXILIARY_FOO_BASE_URL",
        "AUXILIARY_FOO_OTHER", "FOO", "GATEWAY_RELAY_WAKE_URL").map { isHermesInternalSecret(it) })
    emit("policy_blocklist", listOf(
        "OPENAI_API_KEY", "openai_api_key", "ANTHROPIC_API_KEY", "FOO_BAR",
        "MSGRAPH_CLIENT_SECRET", "QQ_STT_API_KEY", "AWS_BEARER_TOKEN_BEDROCK").map {
        policy.isProviderEnvBlocklisted(it, emptySet())
    })
    emit("policy_blocklist_registered", listOf(
        policy.isProviderEnvBlocklisted("MY_CUSTOM_SECRET", setOf("MY_CUSTOM_SECRET")),
        policy.isProviderEnvBlocklisted("MY_CUSTOM_SECRET", emptySet()),
        policy.isProviderEnvBlocklisted("my_custom_secret", setOf("MY_CUSTOM_SECRET")),
    ))
    emit("policy_buzz", listOf("BUZZ_FOO", "buzz_foo", "BUZZ", "FOO_BUZZ").map {
        matchesTerminalFirstPartyPrefix(it)
    })
    emit("policy_gate", listOf(
        "DISCORD_ALLOWED_CHANNELS", "TELEGRAM_ALLOW_ALL_USERS", "GATEWAY_ALLOWED_USERS",
        "FOO_ALLOWED_CHANNELS", "DISCORD_FOO", "SLACK_ALLOWED_CHANNELS").map {
        isProfileGateEnv(it, setOf("DISCORD", "TELEGRAM"))
    })
    val envMap = mutableMapOf("DISCORD_ALLOWED_CHANNELS" to "x", "FOO" to "y", "TELEGRAM_ALLOW_ALL_USERS" to "z")
    emit("policy_strip_gate", stripProfileGateEnv(envMap, setOf("GATEWAY", "QQ")))

    // --- RemoteCommon ---
    emit("remote_prepend_unset", listOf(
        prependUnset("echo hi", emptyList()),
        prependUnset("echo hi", listOf("B", "A")),
        prependUnset("echo hi", listOf("FOO BAR")),
    ))
    emit("remote_bash_argv", listOf(bashArgv("echo hi", false), bashArgv("echo hi", true)))
    val procEnv = mapOf("FOO" to "from-process")
    val (vals, unset) = resolvePassthroughEnv(
        explicitForward = listOf("EXPLICIT_KEY"),
        hermesEnvLoader = HermesEnvLoader { mapOf("BAR" to "from-hermes", "MISSING_KEY" to "", "EXPLICIT_KEY" to "exp") },
        passthroughKeys = setOf("FOO", "OPENAI_API_KEY", "GATEWAY_RELAY_SECRET", "MISSING_KEY", "BAR"),
        multiplexActive = true,
        isGlobalEnv = { it in setOf("GATEWAY_RELAY_WAKE_URL", "GATEWAY_RELAY_DISPLAY_NAME") ||
            it.startsWith("HERMES_KANBAN_") || it.startsWith("HERMES_TELEGRAM_") || it.startsWith("TERMINAL_") },
        resolvePassthroughValue = { _, fb -> fb },
        envPolicy = policy,
        processEnv = procEnv,
    )
    emit("remote_resolve_passthrough", listOf(vals, unset.sorted()))
    val (vals2, unset2) = resolvePassthroughEnv(
        hermesEnvLoader = HermesEnvLoader { mapOf("BAR" to "from-hermes") },
        passthroughKeys = setOf("FOO", "OPENAI_API_KEY", "GATEWAY_RELAY_SECRET", "MISSING_KEY", "BAR"),
        multiplexActive = false,
        isGlobalEnv = { false },
        resolvePassthroughValue = { _, fb -> fb },
        envPolicy = policy,
        processEnv = procEnv,
    )
    emit("remote_resolve_passthrough_nomux", listOf(vals2, unset2.sorted()))
    emit("remote_client_env_with", listOf(
        clientEnvWith(emptyMap()),
        clientEnvWith(mapOf("AAA" to "1"))?.filterKeys { it == "AAA" },
    ))
    emit("remote_run_capture", listOf(
        runCapture(listOf("echo", "hi"), timeoutSeconds = 10.0).let { listOf(it.returncode, it.stdout) },
        runCapture(listOf("false"), timeoutSeconds = 10.0).let { listOf(it.returncode) },
    ))

    // --- Sudo ---
    emit("sudo_looks_like_env", listOf(
        "FOO=bar", "FOO=", "=bar", "1FOO=x", "FOO_BAR=1", "FOO", "FOO-BAR=x").map { looksLikeEnvAssignment(it) })
    emit("sudo_read_shell_token", listOf(
        "echo hi" to 0, "echo 'a b' rest" to 5, "echo \"a\\\"b\" rest" to 5,
        "echo a\\ b rest" to 5, "echo 'unterminated" to 5, "echo " to 5).map {
        readShellToken(it.first, it.second)
    })
    emit("sudo_scan_shell", listOf(
        "echo a && sudo ls", "sudo ls | grep x", "echo 'sudo not' && sudo -u bob id",
        "A && B &", "FOO=1 sudo env").map { c ->
        scanShell(c).map { listOf(it.kind, it.start, it.end, it.atCommandStart) }
    })
    emit("sudo_shlex_split", listOf(
        "sudo apt update", "sudo -u bob 'a b' c", "echo \"x y\"").map { shlexSplit(it) })
    emit("sudo_rewrite", listOf(
        "sudo apt update", "FOO=1 sudo env", "echo sudo; sudo ls",
        "sudo -u bob id && sudo whoami", "echo 'sudo fake'").map { rewriteRealSudoInvocations(it) })
    emit("sudo_count", listOf("sudo a && sudo b", "echo sudo", "sudo -S ls").map {
        countRealSudoInvocations(it)
    })
    emit("sudo_compound_bg", listOf(
        "A && B &", "A & B &", "A; B", "A && B", "A || B & C", "A && B & C && D &").map {
        rewriteCompoundBackground(it)
    })
    val pwSource = FakeSudoSource(configured = "pw123")
    emit("sudo_transform_pw", listOf(
        "sudo apt update", "sudo a && sudo b", "echo hi", null).map {
        transformSudoCommand(it, source = pwSource)
    })
    val noPwSource = FakeSudoSource()
    emit("sudo_transform_nopw", listOf("sudo apt update", "echo hi").map {
        transformSudoCommand(it, source = noPwSource)
    })
    val gwSource = FakeSudoSource(gateway = true)
    val localSource = FakeSudoSource()
    val noUserSource = FakeSudoSource(delegated = true)
    emit("sudo_handle_failure", listOf(
        handleSudoFailure("sudo: a password is required", "gateway", gwSource),
        handleSudoFailure("sudo: no tty present", "gateway", gwSource),
        handleSudoFailure("all good", "gateway", gwSource),
        handleSudoFailure("sudo: a password is required", "local", localSource),
        handleSudoFailure("sudo: a password is required", "local", noUserSource),
    ))
    emit("sudo_wrong_password", listOf(
        "Sorry, try again.", "sudo: 3 incorrect password attempts", "ok",
        "sudo: a password is required", "SUDO: AUTHENTICATION FAILED").map { sudoWrongPasswordFailure(it) })
    val invSource = FakeSudoSource(cached = "cached-pw")
    val inv1 = invalidateCachedSudoOnAuthFailure("sudo ls", "sudo: 3 incorrect password attempts", invSource)
    val invCacheAfter = invSource.cached
    invSource.cached = "cached-pw"
    val inv2 = invalidateCachedSudoOnAuthFailure("sudo ls", "Sorry, try again.", invSource)
    val inv3 = invalidateCachedSudoOnAuthFailure("echo hi", "sudo: 3 incorrect password attempts", invSource)
    val invEnvSource = FakeSudoSource(configured = "pw123", cached = "cached-pw")
    val inv4 = invalidateCachedSudoOnAuthFailure("sudo ls", "sudo: 3 incorrect password attempts", invEnvSource)
    emit("sudo_invalidate_cached", listOf(inv1, invCacheAfter, inv2, inv3, inv4))
    emit("macos_open", listOf(
        "open /tmp/x.pdf" to "Darwin", "open /tmp/x.pdf" to "Linux",
        "open -a Safari https://example.com" to "Darwin",
        "open --hide /tmp/x.pdf" to "Darwin", "echo hi" to "Darwin",
        null to "Darwin").map { transformMacosOpenCommand(it.first, system = it.second) })
    emit("macos_open_ladder", buildMacosOpenRaiseLadder("Safari", "/tmp/x.pdf"))
    emit("macos_osascript", osascriptApp("tell app \"X\" to activate"))

    // --- Truncate / collector ---
    emit("truncate_notice", listOf(
        truncationNotice(100, 2000), truncationNotice(0, 10),
        truncationNotice(1234567, 7654321, label = "TOOL")))
    emit("truncate_split", listOf(100, 101, 0, 1, 1000).map { headTailSplit(it) })
    emit("truncate_head_tail", listOf(
        truncateHeadTail("x".repeat(50), 100),
        truncateHeadTail("abcdefghij".repeat(30), 100),
        truncateHeadTail("a".repeat(1000), 100),
    ))
    val col = BoundedOutputCollector(100)
    col.append("a".repeat(40))
    col.append("b".repeat(40))
    col.append("c".repeat(40))
    emit("collector_window", listOf(col.render(), col.totalCharsValue, col.bufferedChars))
    val col2 = BoundedOutputCollector(100)
    col2.append("x".repeat(250))
    emit("collector_window2", listOf(col2.render(), col2.totalCharsValue))
    val col3 = BoundedOutputCollector(100)
    col3.append("y".repeat(60))
    emit("collector_suffix", listOf(col3.render(suffix = "\n[done]"), col3.render(suffix = "z".repeat(150))))
    val spillDir = Files.createTempDirectory("kotlin-spill-").toFile()
    val spillPath = File(spillDir, "out.log")
    val col4 = BoundedOutputCollector(100, spillPath = spillPath)
    col4.append("s".repeat(250))
    val rendered4 = col4.render()
    val spillText = if (spillPath.exists()) spillPath.readText() else null
    val fin4 = finalizeWaitResult(col4, rendered4, 0)
    emit("collector_spill", listOf(rendered4, fin4["output_total_chars"], spillText, spillPath.exists()))

    // --- PathUtils ---
    emit("path_sanitize", listOf(
        "hello", "a/b/c", "a".repeat(200), "a b", "ünïcode", "", "a..b", "x".repeat(130)).map {
        sanitizeTaskIdForPath(it)
    })

    main2()
}

fun main2() {
    // --- base helpers (SSH env instance se) ---
    val fakeTransport = FakeTransport()
    val fakePolicy = FakePolicy()
    val env = SshEnvironment(
        host = "example.com", user = "u", port = 2222, keyPath = "/home/u/.ssh/id",
        probeOnly = false, syncFiles = false,
        transport = fakeTransport, passthroughPolicy = fakePolicy,
        hermesEnvLoader = HermesEnvLoader { emptyMap() },
    )
    val ctrl = env.controlDir.absolutePath
    emit("base_quote_cwd", listOf("~", "~/", "~/a b", "/tmp/x y", "", "/root", "~/.config/x y").map {
        BaseEnvironment.quoteCwdForCd(it)
    })
    emit("base_quote_shell_path", listOf("/tmp/a b", "/tmp/x").map { env.quoteShellPath(it) })
    val kwargs = env.snapshotScriptKwargs("/home/u")
    emit("base_snapshot_kwargs", norm(mapOf(
        "quoted_cwd" to kwargs.quotedCwd, "quoted_snap" to kwargs.quotedSnap,
        "snap_tmp_template" to kwargs.snapTmpTemplate, "cwd_marker" to kwargs.cwdMarker), ctrl))
    emit("base_wrap_command", norm(env.wrapCommand("echo hi", "/home/u"), ctrl))
    emit("base_embed_stdin", norm(BaseEnvironment.embedStdinHeredoc("echo hi", "line1\nline2")))
    emit("base_redirect_stdin", listOf(BaseEnvironment.redirectStdinFromFile("echo hi", "/tmp/stage-1")))
    emit("base_python_repr", listOf("/etc/passwd", "/root/.hermes", "simple", "a b").map { pythonRepr(it) })
    val kotlinHome = Files.createTempDirectory("kotlin-hermes-home-").toFile()
    emit("base_sandbox_dir", norm(getSandboxDir(kotlinHome).absolutePath, kotlinHome.absolutePath))
    val storeDir = Files.createTempDirectory("kotlin-store-").toFile()
    val store = File(storeDir, "store.json")
    saveJsonStore(store, mapOf("a" to JsonPrimitive(1), "b" to JsonPrimitive("x")))
    emit("base_json_store", listOf(
        loadJsonStore(store),
        loadJsonStore(File("/nonexistent/x.json")),
        loadJsonStore(File(storeDir, "nope.json")),
    ))
    emit("ssh_env_init", listOf(env.snapshotReady, env.cwd, bname(env.controlSocket.absolutePath),
        env.remoteHome, env.remoteHomeDetected))
    val probe = SshEnvironment(
        host = "example.com", user = "u", port = 2222, keyPath = "/home/u/.ssh/id",
        probeOnly = true, syncFiles = false,
        transport = fakeTransport, passthroughPolicy = fakePolicy,
        hermesEnvLoader = HermesEnvLoader { emptyMap() },
    )
    emit("ssh_env_probe", listOf(probe.snapshotReady, probe.remoteHome == "",
        bname(probe.controlSocket.absolutePath) != bname(env.controlSocket.absolutePath)))

    // --- Interrupt ---
    val tid = Thread.currentThread().id
    InterruptState.setInterrupt(true, reason = "test")
    val a1 = InterruptState.isInterrupted()
    InterruptState.setInterrupt(false)
    val a2 = InterruptState.isInterrupted()
    InterruptState.requestYield(tid)
    val a3 = InterruptState.isThreadYieldRequested(tid)
    val a4 = InterruptState.consumeYield(tid)
    val a5 = InterruptState.isThreadYieldRequested(tid)
    emit("interrupt_state", listOf(a1, a2, a3, a4, a5))

    // --- WaitTrace ---
    val logs = mutableListOf<String>()
    val wt = WaitTrace(null, 120, enabled = true, log = { logs.add(it) }, getActivityCallback = { null })
    wt.enter()
    wt.iterations = 3
    wt.naturalExit(0)
    emit("wait_trace", listOf(wt.iterations, logs.isNotEmpty()))
    val logs2 = mutableListOf<String>()
    val wt2 = WaitTrace(null, 120, enabled = false, log = { logs2.add(it) }, getActivityCallback = { null })
    wt2.enter()
    wt2.iterations = 5
    emit("wait_trace_disabled", listOf(wt2.iterations, logs2.size))

    // --- FileSync helpers ---
    emit("filesync_consts", listOf(
        syncBackMaxBytes(),
        Regex("\\d+").replace(syncBackTempPrefix(), "N"),
        quotedRmCommand(listOf("/root/a b", "/root/c")),
        quotedMkdirCommand(listOf("/root/a b", "/root/c")),
        uniqueParentDirs(listOf("/h/a" to "/root/.hermes/skills/a",
            "/h/b" to "/root/.hermes/skills/b", "/h/c" to "/root/.hermes/cred/c")),
    ))
    emit("filesync_sha256", sha256File(
        "/home/hatch/workspace/own-app-lab/project-repo/notes/ssh_environment_test/oracle.py"))
    val mounts = listOf(mapOf(
        "host_path" to "/home/u/.hermes/credentials/a.json",
        "container_path" to "/root/.hermes/credentials/a.json"))
    val skills = listOf(mapOf(
        "host_path" to "/home/u/.hermes/skills/s.md",
        "container_path" to "/root/.hermes/skills/s.md"))
    emit("filesync_iter_sync", listOf(iterSyncFiles("/root/.hermes",
        credentialMounts = { mounts }, skillsFiles = { skills }, cacheFiles = { emptyList() })))
    // tar extract: wahi fixed tars jo oracle.py ne likhe
    val gnuTar = File("/tmp/oracle-ssh-test-tars/gnu.tar")
    val paxTar = File("/tmp/oracle-ssh-test-tars/pax.tar")
    emit("filesync_extract_tar_paths", listOf(gnuTar.absolutePath, paxTar.absolutePath))
    val gnuOut = Files.createTempDirectory("kotlin-gnu-out-").toFile()
    val paxOut = Files.createTempDirectory("kotlin-pax-out-").toFile()
    extractTarFile(gnuTar, gnuOut)
    extractTarFile(paxTar, paxOut)
    fun tree(root: File): List<List<String>> {
        val out = mutableListOf<List<String>>()
        root.walkTopDown().filter { it.isFile }.sortedBy { it.absolutePath }.forEach {
            out.add(listOf(it.relativeTo(root).path.replace(File.separatorChar, '/'), it.readText()))
        }
        return out.sortedBy { it[0] }
    }
    emit("filesync_extract_tar", listOf(tree(gnuOut), tree(paxOut)))

    // --- FileSync manager: sync + sync_back (real temp files) ---
    val tmp = Files.createTempDirectory("kotlin-sync-").toFile()
    val hostA = File(tmp, "a.txt").also { it.writeText("content A") }
    val hostB = File(tmp, "b.txt").also { it.writeText("content B") }
    val up = mutableListOf<List<String>>()
    val dele = mutableListOf<List<String>>()
    val bulkUp = mutableListOf<List<List<String>>>()
    var mapping: List<Pair<String, String>> = listOf(
        hostA.absolutePath to "/root/.hermes/skills/a.txt",
        hostB.absolutePath to "/root/.hermes/credentials/b.json")
    fun normStage(pairs: List<Pair<String, String>>): List<List<String>> {
        return pairs.map { (h, r) ->
            listOf(Regex("hermes-sync-push-[^/]*").replace(h, "hermes-sync-push-X")
                .replace(tmp.absolutePath, "TMP"), r)
        }
    }
    val mgr = FileSyncManager(
        getFilesFn = { mapping },
        uploadFn = { h, r -> up.add(listOf(h, r)) },
        deleteFn = { ps -> dele.add(ps) },
        bulkUploadFn = { fs -> bulkUp.add(normStage(fs)) },
        bulkDownloadFn = null,
        hermesHome = tmp,
        credentialHostPathsFn = { setOf("/home/u/.hermes/credentials/a.json") },
    )
    val plan = mgr.planSync(mapping)
    emit("filesync_plan", listOf(
        plan.first.map { listOf(it.first.replace(tmp.absolutePath, "TMP"), it.second) },
        plan.second.entries.associate { (k, v) -> k to v.second },
        plan.third,
    ))
    mgr.sync(force = true)
    emit("filesync_sync", listOf(up, bulkUp))
    mgr.sync() // rate-limited: dobara nahi
    emit("filesync_sync_ratelimited", listOf(bulkUp.size, up.size))
    hostA.writeText("content A2")
    hostA.setLastModified(1_000_000_000_000L)
    mapping = listOf(hostA.absolutePath to "/root/.hermes/skills/a.txt")
    mgr.sync(force = true)
    emit("filesync_sync2", listOf(if (bulkUp.isNotEmpty()) bulkUp.last() else emptyList<List<String>>(), dele))
    // sync_back: tar me unchanged + changed + nayi file
    val tarA = File(tmp, "tar-a.txt").also { it.writeText("content A2") }
    val tarB = File(tmp, "tar-b.txt").also { it.writeText("CHANGED B") }
    val tarNew = File(tmp, "tar-new.txt").also { it.writeText("new file") }
    val mgr2 = FileSyncManager(
        getFilesFn = { mapping },
        uploadFn = { h, r -> up.add(listOf(h, r)) },
        deleteFn = { ps -> dele.add(ps) },
        bulkUploadFn = { fs -> bulkUp.add(normStage(fs)) },
        bulkDownloadFn = { dest ->
            dest.writeBytes(env.buildTarBytes(listOf(
                tarA to "root/.hermes/skills/a.txt",
                tarB to "root/.hermes/credentials/b.json",
                tarNew to "root/.hermes/skills/new.md",
            )))
        },
        hermesHome = tmp,
        credentialHostPathsFn = { setOf("/home/u/.hermes/credentials/a.json") },
    )
    // mgr2 ko mgr wali state do: sync karke pushed hashes banao (state share nahi hoti —
    // isliye sync_back se pehle wahi sync sequence dobara chalao)
    mgr2.sync(force = true)
    mgr2.syncBack()
    val newFile = File(tmp, "new.md")
    emit("filesync_sync_back", listOf(
        hostA.readText(), hostB.readText(),
        if (newFile.exists()) newFile.readText() else null,
    ))

    main3(env, fakeTransport, fakePolicy, tmp, hostA, hostB)
}

fun main3(env: SshEnvironment, fakeTransport: FakeTransport, fakePolicy: FakePolicy, tmp: File, hostA: File, hostB: File) {
    val ctrl = env.controlDir.absolutePath
    // --- SSH methods ---
    emit("ssh_control_socket_for", listOf(
        bname(env.controlSocketFor(emptyList()).absolutePath),
        bname(env.controlSocketFor(listOf("B", "A")).absolutePath),
        bname(env.controlSocketFor(listOf("A", "B")).absolutePath),
    ))
    val sib = File(env.controlDir, bname(env.controlSocket.absolutePath).take(8) + "deadbeef.sock")
    sib.createNewFile()
    emit("ssh_control_sockets", env.controlSockets().map { bname(it.absolutePath) })
    sib.delete()
    emit("ssh_target_flags", listOf(env.targetFlags("-p"), env.targetFlags("-P")))
    emit("ssh_build_command", listOf(
        env.buildSshCommand(),
        env.buildSshCommand(sendEnv = listOf("B", "A")),
        env.buildSshCommand(extraArgs = listOf("-v"), sendEnv = listOf("X")),
    ))
    fakeTransport.runCaptureRecord.clear()
    env.runSshChecked("true", 10.0, "ok", "subj")
    emit("ssh_run_ssh_checked_ok", listOf(fakeTransport.runCaptureRecord))
    val origRunCaptureFn = fakeTransport.runCaptureFn
    fakeTransport.runCaptureFn = { cmd, _ -> CapturedProcess(1, "", "Permission denied (publickey)") }
    try {
        env.runSshChecked("false", 10.0, "remote rm failed", "Remote file cleanup on example.com")
        emit("ssh_run_ssh_checked_fail", listOf("NO ERROR"))
    } catch (e: EnvironmentConnectionError) {
        emit("ssh_run_ssh_checked_fail", listOf(e.message, e.retryHint))
    } finally {
        fakeTransport.runCaptureFn = origRunCaptureFn
    }
    // establish fail / timeout (constructor)
    fakeTransport.runCaptureFn = { cmd, _ -> CapturedProcess(1, "", "Permission denied (publickey)") }
    try {
        SshEnvironment("example.com", "u", port = 2222, keyPath = "/home/u/.ssh/id",
            probeOnly = true, syncFiles = false, transport = fakeTransport,
            passthroughPolicy = fakePolicy, hermesEnvLoader = HermesEnvLoader { emptyMap() })
        emit("ssh_establish_fail", listOf("NO ERROR"))
    } catch (e: EnvironmentConnectionError) {
        emit("ssh_establish_fail", listOf(e.message, e.retryHint))
    } finally {
        fakeTransport.runCaptureFn = origRunCaptureFn
    }
    fakeTransport.runCaptureFn = { cmd, timeout -> throw ProcessTimeoutException(cmd, timeout) }
    try {
        SshEnvironment("example.com", "u", port = 2222, keyPath = "/home/u/.ssh/id",
            probeOnly = true, syncFiles = false, transport = fakeTransport,
            passthroughPolicy = fakePolicy, hermesEnvLoader = HermesEnvLoader { emptyMap() })
        emit("ssh_establish_timeout", listOf("NO ERROR"))
    } catch (e: EnvironmentConnectionError) {
        emit("ssh_establish_timeout", listOf(e.message, e.retryHint))
    } finally {
        fakeTransport.runCaptureFn = origRunCaptureFn
    }
    // detect home fallback
    fakeTransport.runCaptureFn = { cmd, _ -> CapturedProcess(1, "", "Permission denied (publickey)") }
    try {
        emit("ssh_detect_home_fail", listOf(env.detectRemoteHome()))
    } finally {
        fakeTransport.runCaptureFn = origRunCaptureFn
    }
    // ensure dirs / scp / delete
    fakeTransport.runCaptureRecord.clear()
    env.ensureRemoteDirs()
    emit("ssh_ensure_dirs", listOf(fakeTransport.runCaptureRecord))
    fakeTransport.runCaptureRecord.clear()
    env.scpUpload("/tmp/a.txt", "/home/u/.hermes/skills/a.txt")
    emit("ssh_scp_upload", listOf(fakeTransport.runCaptureRecord))
    fakeTransport.runCaptureRecord.clear()
    env.sshDelete(listOf("/home/u/.hermes/skills/old.txt"))
    emit("ssh_delete", listOf(fakeTransport.runCaptureRecord))
    // bulk upload (fake tar stdout + ssh stdin sink)
    fakeTransport.bulkPopenRecord.clear()
    val tarOut = "FAKE-TAR-STREAM-0123456789".toByteArray(Charsets.UTF_8)
    var lastSshHandle: FakeHandle? = null
    val origPopenFn = fakeTransport.popenFn
    fakeTransport.popenFn = { cmd, stdinData, envMap ->
        if (cmd.isNotEmpty() && cmd[0] == "tar") {
            FakeHandle(stdoutBytes = tarOut, rc = 0)
        } else {
            val h = FakeHandle("", 0)
            lastSshHandle = h
            h
        }
    }
    try {
        fakeTransport.runCaptureRecord.clear()
        env.sshBulkUpload(listOf(
            hostA.absolutePath to "/home/u/.hermes/skills/a.txt",
            hostB.absolutePath to "/home/u/.hermes/credentials/b.json"))
        val bulkRec = fakeTransport.bulkPopenRecord.map { argv ->
            argv.map { Regex("hermes-ssh-bulk-[^/\\s]*").replace(it, "hermes-ssh-bulk-X") }
        }
        emit("ssh_bulk_upload", listOf(fakeTransport.runCaptureRecord, bulkRec))
        kt("ssh_bulk_upload_pump", lastSshHandle?.stdinSink?.toByteArray()?.toString(Charsets.UTF_8))
    } finally {
        fakeTransport.popenFn = origPopenFn
    }
    try {
        env.sshBulkUpload(listOf(hostA.absolutePath to "/etc/passwd"))
        emit("ssh_bulk_upload_escape", listOf("NO ERROR"))
    } catch (e: RuntimeException) {
        emit("ssh_bulk_upload_escape", listOf(e.message))
    }
    // bulk download (fake runToFile)
    val dlState = object {
        var rc = 0
        var stderr = ""
    }
    val origRunToFile = fakeTransport.runToFileFn
    fakeTransport.runToFileFn = { cmd, dest, _ ->
        dest.writeBytes("FAKE-TAR-BYTES".toByteArray())
        CapturedProcess(dlState.rc, "", dlState.stderr)
    }
    try {
        val dest = File(tmp, "dl.tar")
        dlState.rc = 0
        dlState.stderr = ""
        env.sshBulkDownload(dest)
        emit("ssh_bulk_download_ok", listOf(dest.readText()))
        dlState.rc = 2
        dlState.stderr = "tar: x.sock: socket ignored\n"
        env.sshBulkDownload(dest)
        emit("ssh_bulk_download_tolerated", listOf("OK"))
        dlState.rc = 2
        dlState.stderr = "tar: something broke\n"
        try {
            env.sshBulkDownload(dest)
            emit("ssh_bulk_download_rc2_bad", listOf("NO ERROR"))
        } catch (e: EnvironmentConnectionError) {
            emit("ssh_bulk_download_rc2_bad", listOf(e.message, e.retryHint))
        }
        dlState.rc = 1
        dlState.stderr = "boom\n"
        try {
            env.sshBulkDownload(dest)
            emit("ssh_bulk_download_rc1", listOf("NO ERROR"))
        } catch (e: EnvironmentConnectionError) {
            emit("ssh_bulk_download_rc1", listOf(e.message, e.retryHint))
        }
    } finally {
        fakeTransport.runToFileFn = origRunToFile
    }
    // run_bash: passthrough + argv
    fakePolicy.passthrough = setOf("FOO")
    fakePolicy.processEnvMap = mapOf("FOO" to "bar-val")
    fakeTransport.popenRecord.clear()
    val proc = env.runBash("echo hi")
    emit("ssh_run_bash", listOf(norm(fakeTransport.popenRecord, ctrl)))
    // execute(): full flow
    fakeTransport.popenRecord.clear()
    val result = env.execute("echo hello")
    emit("ssh_execute", listOf(result, norm(fakeTransport.popenRecord, ctrl)))
    // fetch_file
    val dest2 = File(tmp, "fetched.txt")
    env.fetchFile("/home/u/.hermes/skills/a.txt", dest2, maxBytes = 1000)
    emit("ssh_fetch_file", listOf(dest2.readText(), null))
    fakePolicy.passthrough = emptySet()
    fakePolicy.processEnvMap = emptyMap()
    // cleanup: socket file banao, -O exit record karo
    env.controlSocket.createNewFile()
    fakeTransport.runCaptureRecord.clear()
    env.cleanup()
    emit("ssh_cleanup", listOf(fakeTransport.runCaptureRecord, env.controlSocket.exists()))

    // --- streams ---
    emit("streams_tcp_relay", TCP_RELAY)
    emit("streams_exec_prefix", listOf(execPrefix(env), supportsStreams(env)))
    emit("streams_remote_argv", listOf(
        remoteArgv(listOf("ssh", "-o", "x"), listOf("echo", "a b"), env = mapOf("FOO" to "v v"), shellJoined = false),
        remoteArgv(listOf("ssh", "-o", "x"), listOf("echo", "a b"), env = mapOf("FOO" to "v v"), shellJoined = true),
        remoteArgv(listOf("ssh"), listOf("ls"), env = null),
    ))
    emit("streams_shell_joined", listOf(shellJoined(env)))
    emit("streams_remote_command", listOf(remoteCommand(env, listOf("echo", "hi"), childEnv = mapOf("A" to "1"))))
    emit("streams_open_stream", listOf(listOf(remoteCommand(env, listOf("python3", "-c", "x"), childEnv = null, user = null))))
    emit("streams_run_in", listOf(remoteCommand(env, listOf("echo", "hi"), childEnv = null, user = null)))
    val pf1 = forwardPort(env, 9999)
    val pf2 = forwardPort(env, 9999)
    val pf3 = forwardPort(env, 8888)
    emit("streams_forward_port", listOf(listOf(pf1 > 0, pf1 == pf2, pf1 != pf3)))
}
