package com.hermes.agent.agent

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.time.Instant

/**
 * Shell hooks — asal `agent/shell_hooks.py` ka config + jawab wala hissa.
 *
 * Asal roop: `hooks:` config se shell script darj hote hain, pehli baar
 * allowlist consent (TTY prompt / `--accept-hooks` /
 * `hooks_auto_accept`) ke baad plugin hook manager par callback bante
 * hain, aur har `invoke_hook()` site par script stdin JSON lekar chalta
 * hai. Uska stdout JSON (`{"action": "block"|"modify", ...}` /
 * `{"context": ...}`) wapas dispatcher me jata hai.
 *
 * **Android par shell hai hi nahi** — isliye yaha do hisse hain:
 *
 * 1. **Config model (yeh file)** — asal jaisa parse + validate +
 *    jawab-parse + allowlist. `command:` wali entry sirf config data
 *    hai: [ShellHookSupport.registerFromConfig] use kabhi execute
 *    NAHI karta, sirf darj karke batata hai ki Android par shell
 *    nahi chalti. Koi arbitrary shell command kabhi nahi chalegi.
 * 2. **Chalne wala roop ([HookBus])** — Kotlin callbacks. Jo kaam asal
 *    me shell script karta tha, woh Android par ek Kotlin hook
 *    karta hai, wahi event + wahi wire-shape jawab ke saath.
 *
 * `hermes hooks list/test/revoke/doctor` wali CLI satah isi model par
 * banegi (§11) — parse, allowlist aur smoke-test helpers yahi hain.
 */
object ShellHookConstants {
    /** Asal `DEFAULT_TIMEOUT_SECONDS`. */
    const val DEFAULT_TIMEOUT_SECONDS = 60

    /** Asal `MAX_TIMEOUT_SECONDS`. */
    const val MAX_TIMEOUT_SECONDS = 300

    /** Asal `ALLOWLIST_FILENAME`. */
    const val ALLOWLIST_FILENAME = "shell-hooks-allowlist.json"

    /** Asal `BLOCK_EXIT_CODE` — exit 2 bina JSON ke bhi block karta hai. */
    const val BLOCK_EXIT_CODE = 2

    /** Asal `_BLOCKING_EVENTS` — sirf in par block/fail_closed chalta hai. */
    val BLOCKING_EVENTS: Set<String> = setOf("pre_tool_call")

    /** Asal `_TOOL_EVENTS` — sirf in par `matcher` mana jata hai. */
    val TOOL_EVENTS: Set<String> = setOf("pre_tool_call", "post_tool_call")

    /** Asal `SHELL_UNSUPPORTED_HOOKS` — inka nirdesh parser ke paas channel hi nahi. */
    val SHELL_UNSUPPORTED_HOOKS: Set<String> = setOf("transform_api_error_classification")

    /** Asal `_DEFAULT_BLOCK_MESSAGE`. */
    const val DEFAULT_BLOCK_MESSAGE = "Blocked by shell hook."

    /** Asal `_SCRIPT_EXTENSIONS` — script pehchanne ke liye. */
    val SCRIPT_EXTENSIONS: List<String> = listOf(
        ".sh", ".bash", ".zsh", ".fish", ".py", ".pyw", ".rb", ".pl",
        ".lua", ".js", ".mjs", ".cjs", ".ts"
    )
}

/**
 * `hooks:` ki ek entry ka parse kiya hua roop (asal `ShellHookSpec`).
 * `command` yaha sirf pehchan + list/doctor ke liye hai — Android par
 * yeh command kabhi execute nahi hoti.
 */
data class ShellHookSpec(
    val event: String,
    val command: String,
    val matcher: String? = null,
    val timeout: Int = ShellHookConstants.DEFAULT_TIMEOUT_SECONDS,
    val failClosed: Boolean = false
) {
    /** Compile kiya hua matcher — galat regex par null (literal fallback). */
    val compiledMatcher: Regex? = try {
        matcher?.let { Regex(it) }
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Asal `_ToolMatcherMixin.matches_tool` — regex `fullmatch` jaisa. */
    fun matchesTool(toolName: String?): Boolean {
        if (matcher.isNullOrEmpty()) return true
        if (toolName == null) return false
        val compiled = compiledMatcher
        if (compiled == null) return toolName == matcher
        return compiled.matchEntire(toolName) != null
    }
}

/**
 * `hooks:` block parse karo (asal `_parse_hooks_block` +
 * `_parse_single_entry`): kharab entry warn-and-skip, kabhi throw
 * nahi. `output_spill`/`outbound` reserve hisse hain (event nahi);
 * `SHELL_UNSUPPORTED_HOOKS` zor se mana hota hai (chup-chaap ignore
 * nahi); anjaan event par did-you-mean sujhav milta hai.
 */
fun parseHooksConfig(config: JsonObject?): List<ShellHookSpec> {
    if (config == null) return emptyList()
    val hooksCfg = config["hooks"] as? JsonObject ?: return emptyList()
    val specs = mutableListOf<ShellHookSpec>()
    for ((eventName, entries) in hooksCfg) {
        if (eventName in setOf("output_spill", "outbound")) continue
        if (eventName in ShellHookConstants.SHELL_UNSUPPORTED_HOOKS) {
            Log.w(TAG, "hook event '$eventName' is Python-plugin-only: shell hooks cannot return its directive, so this registration is refused rather than silently ignored")
            continue
        }
        if (eventName !in OutboundWebhookConstants.VALID_HOOKS) {
            val suggestion = didYouMeanHookEvent(eventName)
            if (suggestion != null) {
                Log.w(TAG, "unknown hook event '$eventName' in hooks: config — did you mean '$suggestion'?")
            } else {
                Log.w(TAG, "unknown hook event '$eventName' in hooks: config (valid: ${OutboundWebhookConstants.VALID_HOOKS.sorted().joinToString(", ")})")
            }
            continue
        }
        if (entries is JsonNull) continue
        if (entries !is JsonArray) {
            Log.w(TAG, "hooks.$eventName must be a list of hook definitions; got ${entries::class.simpleName}")
            continue
        }
        entries.forEachIndexed { index, raw ->
            parseSingleHookEntry(eventName, index, raw)?.let { specs.add(it) }
        }
    }
    return specs
}

/** Bina darj kiye `hooks:` parse karo (asal `iter_configured_hooks`). */
fun iterConfiguredHooks(config: JsonObject?): List<ShellHookSpec> = parseHooksConfig(config)

/** Asal `_parse_single_entry` — ek entry, warn-and-skip. */
fun parseSingleHookEntry(event: String, index: Int, raw: JsonElement): ShellHookSpec? {
    fun warn(msg: String) = Log.w(TAG, "hooks.$event[$index]$msg")
    val obj = raw as? JsonObject
    if (obj == null) {
        warn(" must be a mapping with a 'command' key; got ${raw::class.simpleName}")
        return null
    }
    val command = (obj["command"] as? JsonPrimitive)?.contentOrNull?.trim()
    if (command.isNullOrEmpty()) {
        warn(" is missing a non-empty 'command' field")
        return null
    }
    var matcher = (obj["matcher"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
    if (matcher != null && event !in ShellHookConstants.TOOL_EVENTS) {
        warn(".matcher='$matcher' will be ignored at runtime — the matcher field is only honored for pre_tool_call / post_tool_call. The hook will fire on every $event event.")
        matcher = null
    }
    var timeout = ShellHookConstants.DEFAULT_TIMEOUT_SECONDS
    val timeoutRaw = obj["timeout"]
    if (timeoutRaw != null) {
        val parsed = (timeoutRaw as? JsonPrimitive)?.content?.toIntOrNull()
        if (parsed == null) {
            warn(".timeout must be an int (got $timeoutRaw); using default ${ShellHookConstants.DEFAULT_TIMEOUT_SECONDS}s")
        } else {
            timeout = parsed
        }
    }
    if (timeout < 1) {
        warn(".timeout must be >=1; using default ${ShellHookConstants.DEFAULT_TIMEOUT_SECONDS}s")
        timeout = ShellHookConstants.DEFAULT_TIMEOUT_SECONDS
    } else if (timeout > ShellHookConstants.MAX_TIMEOUT_SECONDS) {
        warn(".timeout=${timeout}s exceeds max ${ShellHookConstants.MAX_TIMEOUT_SECONDS}s; clamping")
        timeout = ShellHookConstants.MAX_TIMEOUT_SECONDS
    }
    // `fail_closed` (canonical) `failClosed` (Cursor/Claude-Code compat) par jeetta hai.
    var failClosed = obj["fail_closed"] ?: obj["failClosed"]
    val failClosedBool = when (val v = failClosed) {
        null -> false
        is JsonPrimitive -> v.content.toBooleanStrictOrNull() ?: run {
            warn(".fail_closed must be a boolean (got $v); using default false (fail open)")
            false
        }
        else -> run {
            warn(".fail_closed must be a boolean (got $v); using default false (fail open)")
            false
        }
    }
    var failClosedFinal = failClosedBool
    if (failClosedFinal && event !in ShellHookConstants.BLOCKING_EVENTS) {
        warn(".fail_closed=true will be ignored at runtime — fail_closed only applies to blocking-capable events (${ShellHookConstants.BLOCKING_EVENTS.sorted().joinToString(", ")}). The hook will fail open on $event like any other hook.")
        failClosedFinal = false
    }
    return ShellHookSpec(
        event = event,
        command = command,
        matcher = matcher,
        timeout = timeout,
        failClosed = failClosedFinal
    )
}

/**
 * Asal `_resolve_effective_accept` ka Android hissa: sirf config
 * `hooks_auto_accept` (bool ya truthy string). Asal ke `--accept-hooks`
 * arg aur `HERMES_ACCEPT_HOOKS` env ka Android par koi saathi nahi —
 * process env ko user badal nahi sakta.
 */
fun hooksAutoAccept(config: JsonObject?): Boolean {
    val raw = config?.get("hooks_auto_accept") as? JsonPrimitive ?: return false
    val content = raw.contentOrNull?.trim()?.lowercase() ?: return false
    if (content == "true") return true
    if (content == "false") return false
    return content in setOf("1", "yes", "on")
}

/**
 * Hook stdin payload — asal `_serialize_payload` + `_payload_fields`:
 * key order wire order hai: hook_event_name, tool_name, tool_input,
 * session_id, cwd, profile, extra. `tool_name`/`args`/`session_id`/
 * `parent_session_id` top-level hain, baaki `extra` me jata hai.
 */
fun shellHookPayload(
    event: String,
    kwargs: Map<String, JsonElement?>,
    cwd: String,
    profile: String
): String {
    val topLevelKeys = setOf("tool_name", "args", "session_id", "parent_session_id")
    val toolInput = kwargs["args"].let { if (it is JsonObject) it else JsonNull }
    val sessionId = (kwargs["session_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        ?: (kwargs["parent_session_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        ?: ""
    val extra = buildJsonObject {
        for ((k, v) in kwargs) {
            if (k !in topLevelKeys) put(k, v ?: JsonNull)
        }
    }
    val payload = buildJsonObject {
        put("hook_event_name", JsonPrimitive(event))
        put("tool_name", kwargs["tool_name"] ?: JsonNull)
        put("tool_input", toolInput)
        put("session_id", JsonPrimitive(sessionId))
        put("cwd", JsonPrimitive(cwd))
        put("profile", JsonPrimitive(profile))
        put("extra", extra)
    }
    return Json.encodeToString(JsonObject.serializer(), payload)
}

/**
 * Hook ke stdout JSON ko Hermes wire-shape me badlo (asal
 * `_parse_response`): khaali ya galat JSON par null.
 */
fun parseHookResponse(event: String, stdout: String): JsonObject? {
    val text = stdout.trim()
    if (text.isEmpty()) return null
    val data = try {
        Json.parseToJsonElement(text)
    } catch (e: Exception) {
        Log.w(TAG, "shell hook stdout was not valid JSON (event=$event): ${text.take(200)}")
        return null
    }
    if (data !is JsonObject) return null
    return when (event) {
        "pre_tool_call" -> parsePreToolCallResponse(data)
        "pre_verify" -> parsePreVerifyResponse(data)
        else -> parseContextResponse(data)
    }
}

/** Asal `_parse_pre_tool_call` — Hermes `action` phir Claude-Code `decision` dialect. */
fun parsePreToolCallResponse(data: JsonObject): JsonObject? {
    val dialects = listOf(
        Triple("action", "message", "args"),
        Triple("decision", "reason", "tool_input")
    )
    for ((verb, primary, payloadKey) in dialects) {
        val verbValue = (data[verb] as? JsonPrimitive)?.contentOrNull
        if (verbValue == "block") {
            val message = blockMessage(
                (data[primary] as? JsonPrimitive)?.contentOrNull,
                (data[if (verb == "action") "reason" else "message"] as? JsonPrimitive)?.contentOrNull
            )
            return buildJsonObject {
                put("action", JsonPrimitive("block"))
                put("message", JsonPrimitive(message))
            }
        }
    }
    for ((verb, _, payloadKey) in dialects) {
        val verbValue = (data[verb] as? JsonPrimitive)?.contentOrNull
        if (verbValue == "modify") {
            val payload = data[payloadKey] as? JsonObject
            if (payload != null) {
                return buildJsonObject {
                    put("action", JsonPrimitive("modify"))
                    put("args", payload)
                }
            }
        }
    }
    // Hermes-only: `action: approve` — human-approval gate ko escalate.
    if ((data["action"] as? JsonPrimitive)?.contentOrNull == "approve") {
        val directive = buildJsonObject {
            put("action", JsonPrimitive("approve"))
            val message = (data["message"] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!message.isNullOrEmpty()) put("message", JsonPrimitive(message))
            val ruleKey = (data["rule_key"] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!ruleKey.isNullOrEmpty()) put("rule_key", JsonPrimitive(ruleKey))
        }
        return directive
    }
    return null
}

/** Asal `_parse_pre_verify` — "continue"/"block" + message. */
fun parsePreVerifyResponse(data: JsonObject): JsonObject? {
    val action = ((data["action"] as? JsonPrimitive)?.contentOrNull
        ?: (data["decision"] as? JsonPrimitive)?.contentOrNull
        ?: "").trim().lowercase()
    val message = (data["message"] as? JsonPrimitive)?.contentOrNull
        ?: (data["reason"] as? JsonPrimitive)?.contentOrNull
    if (action in setOf("continue", "block") && !message.isNullOrBlank()) {
        return buildJsonObject {
            put("action", JsonPrimitive("continue"))
            put("message", JsonPrimitive(message.trim()))
        }
    }
    return null
}

/** Asal `_parse_context` — `{"context": str}`. */
fun parseContextResponse(data: JsonObject): JsonObject? {
    val context = (data["context"] as? JsonPrimitive)?.contentOrNull
    return if (!context.isNullOrBlank()) {
        buildJsonObject { put("context", JsonPrimitive(context.trim())) }
    } else {
        null
    }
}

/** Asal `_block_message` — pehla valid string, warna default. */
fun blockMessage(primary: String?, secondary: String?): String {
    val raw = primary?.takeIf { it.isNotEmpty() } ?: secondary?.takeIf { it.isNotEmpty() }
    return raw ?: ShellHookConstants.DEFAULT_BLOCK_MESSAGE
}

/**
 * Spawn natije ko hook contribution me badlo (asal `_evaluate_result`):
 * spawn error / timeout — fail-open (null) jab tak spec `fail_closed`
 * na ho blocking event par; exit 2 blocking event par — block (stdout
 * block JSON, phir stderr, phir default); baaki non-zero exit — stdout
 * phir bhi parse hota hai; fail-closed par bina nirdesh ke block.
 *
 * [returnCode] null = spawn hi nahi hua (error); [stderr] 400 chars
 * tak kaata jata hai (asal `_STDERR_MESSAGE_LIMIT`).
 */
fun evaluateShellHookResult(
    spec: ShellHookSpec,
    returnCode: Int?,
    stdout: String,
    stderr: String,
    timedOut: Boolean,
    error: String?
): JsonObject? {
    val blockingEvent = spec.event in ShellHookConstants.BLOCKING_EVENTS
    val failClosed = spec.failClosed && blockingEvent
    if (error != null) {
        Log.w(TAG, "shell hook failed (event=${spec.event} command=${spec.command}): $error")
    } else if (timedOut) {
        Log.w(TAG, "shell hook timed out (event=${spec.event} command=${spec.command})")
    }
    if (error != null || timedOut) {
        if (!failClosed) return null
        return buildJsonObject {
            put("action", JsonPrimitive("block"))
            put(
                "message",
                JsonPrimitive("hook ${spec.command} failed closed: ${error ?: "timed out after ${spec.timeout}s"}")
            )
        }
    }
    val stderrTrimmed = stderr.trim().take(400)
    if (stderrTrimmed.isNotEmpty()) {
        Log.d(TAG, "shell hook stderr (event=${spec.event} command=${spec.command}): $stderrTrimmed")
    }
    if (returnCode == ShellHookConstants.BLOCK_EXIT_CODE && blockingEvent) {
        val parsed = parseHookResponse(spec.event, stdout)
        if (parsed != null && (parsed["action"] as? JsonPrimitive)?.contentOrNull == "block") {
            return parsed
        }
        val message = stderrTrimmed.ifEmpty { ShellHookConstants.DEFAULT_BLOCK_MESSAGE }
        Log.i(TAG, "shell hook exited ${ShellHookConstants.BLOCK_EXIT_CODE} — blocking (event=${spec.event} command=${spec.command}): $message")
        return buildJsonObject {
            put("action", JsonPrimitive("block"))
            put("message", JsonPrimitive(message))
        }
    }
    if (returnCode != 0 && returnCode != null) {
        Log.w(TAG, "shell hook exited $returnCode (event=${spec.event} command=${spec.command}); stderr=$stderrTrimmed")
    }
    val stdoutTrimmed = stdout.trim()
    val parsed = parseHookResponse(spec.event, stdout)
    if (parsed == null && failClosed && returnCode != 0 && returnCode != null) {
        return buildJsonObject {
            put("action", JsonPrimitive("block"))
            put("message", JsonPrimitive("hook ${spec.command} failed closed: hook exited $returnCode with no directive"))
        }
    }
    if (parsed == null && failClosed && stdoutTrimmed.isNotEmpty() && !isJsonObject(stdoutTrimmed)) {
        return buildJsonObject {
            put("action", JsonPrimitive("block"))
            put("message", JsonPrimitive("hook ${spec.command} failed closed: unparseable stdout (expected a JSON object)"))
        }
    }
    return parsed
}

/** Asal `_is_json_object`. */
fun isJsonObject(text: String): Boolean {
    return try {
        Json.parseToJsonElement(text) is JsonObject
    } catch (e: Exception) {
        false
    }
}

/**
 * Anjaan event ke liye did-you-mean (asal `difflib.get_close_matches`,
 * cutoff 0.6) — Levenshtein similarity par.
 */
fun didYouMeanHookEvent(event: String): String? {
    var best: String? = null
    var bestScore = 0.6
    for (valid in OutboundWebhookConstants.VALID_HOOKS) {
        val score = stringSimilarity(event, valid)
        if (score > bestScore) {
            bestScore = score
            best = valid
        }
    }
    return best
}

/** 1 - (Levenshtein / max len). */
fun stringSimilarity(a: String, b: String): Double {
    if (a == b) return 1.0
    val maxLen = maxOf(a.length, b.length)
    if (maxLen == 0) return 1.0
    return 1.0 - levenshtein(a, b).toDouble() / maxLen.toDouble()
}

fun levenshtein(a: String, b: String): Int {
    val prev = IntArray(b.length + 1) { it }
    val curr = IntArray(b.length + 1)
    for (i in 1..a.length) {
        curr[0] = i
        for (j in 1..b.length) {
            curr[j] = minOf(
                prev[j] + 1,
                curr[j - 1] + 1,
                prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
            )
        }
        prev.indices.forEach { prev[it] = curr[it] }
    }
    return prev[b.length]
}

/**
 * Shell-hook allowlist — asal `shell-hooks-allowlist.json` ka roop
 * (`approvals` list: event, command, approved_at, script_mtime_at_
 * approval). Android par yeh sirf list/doctor satah ke liye hai:
 * approval kisi shell command ko nahi chalata (shell hai hi nahi),
 * sirf yeh darj karta hai ki config kab approve hui thi.
 */
class HookAllowlist(private val homeDir: File) {
    private val json = Json { ignoreUnknownKeys = true }

    fun allowlistFile(): File = File(homeDir, ShellHookConstants.ALLOWLIST_FILENAME)

    fun load(): JsonObject {
        return try {
            val parsed = json.parseToJsonElement(allowlistFile().readText(Charsets.UTF_8))
            if (parsed is JsonObject) parsed else JsonObject(mapOf("approvals" to JsonArray(emptyList())))
        } catch (e: Exception) {
            JsonObject(mapOf("approvals" to JsonArray(emptyList())))
        }
    }

    fun save(data: JsonObject) {
        val file = allowlistFile()
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(JsonObject.serializer(), data), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json.encodeToString(JsonObject.serializer(), data), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist shell hook allowlist to $file: ${e.message}. The approval is in-memory for this run.")
        }
    }

    fun approvals(): List<JsonObject> {
        val data = load()
        val raw = data["approvals"] as? JsonArray ?: return emptyList()
        return raw.mapNotNull { it as? JsonObject }
    }

    fun entryFor(event: String, command: String): JsonObject? {
        return approvals().firstOrNull {
            (it["event"] as? JsonPrimitive)?.contentOrNull == event &&
                (it["command"] as? JsonPrimitive)?.contentOrNull == command
        }
    }

    fun isAllowlisted(event: String, command: String): Boolean = entryFor(event, command) != null

    /** Asal `_record_approval` — purani entry hata kar nayi daalo. */
    fun recordApproval(event: String, command: String) {
        val entry = buildJsonObject {
            put("event", JsonPrimitive(event))
            put("command", JsonPrimitive(command))
            put("approved_at", JsonPrimitive(Instant.now().toString()))
            scriptMtimeIso(command)?.let { put("script_mtime_at_approval", JsonPrimitive(it)) }
        }
        val kept = approvals().filterNot {
            (it["event"] as? JsonPrimitive)?.contentOrNull == event &&
                (it["command"] as? JsonPrimitive)?.contentOrNull == command
        }
        val data = buildJsonObject {
            put("approvals", JsonArray(kept + entry))
        }
        save(data)
    }

    /** Asal `revoke` — is command ki saari entries hatao; ginti wapas. */
    fun revoke(command: String): Int {
        val before = approvals()
        val kept = before.filterNot {
            (it["command"] as? JsonPrimitive)?.contentOrNull == command
        }
        val data = buildJsonObject { put("approvals", JsonArray(kept)) }
        save(data)
        return before.size - kept.size
    }

    /** Asal `script_mtime_iso` — script path ki ISO-8601 mtime, na mile toh null. */
    fun scriptMtimeIso(command: String): String? {
        val path = commandScriptPath(command)
        return try {
            val expanded = if (path.startsWith("~")) {
                File(homeDir, path.removePrefix("~/")).absolutePath
            } else {
                path
            }
            val file = File(expanded)
            if (!file.exists()) null else Instant.ofEpochMilli(file.lastModified()).toString()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Asal `script_is_executable` — bare script ko X_OK, interpreter
     * wale ko R_OK chahiye. Android par script chalti hi nahi, isliye
     * yeh sirf `hermes hooks doctor` ki jaanch ke liye hai.
     */
    fun scriptIsExecutable(command: String): Boolean {
        val path = commandScriptPath(command)
        val expanded = if (path.startsWith("~")) {
            File(homeDir, path.removePrefix("~/"))
        } else {
            File(path)
        }
        if (!expanded.isFile) return false
        val argv = try {
            splitCommandLine(command)
        } catch (e: Exception) {
            null
        } ?: return false
        return if (argv.isNotEmpty() && argv[0] == path) expanded.canExecute() else expanded.canRead()
    }

    /**
     * Asal `_command_script_path` — script extension wala pehla token,
     * warna path jaisa token, warna pehla token.
     */
    fun commandScriptPath(command: String): String {
        val parts = try {
            splitCommandLine(command)
        } catch (e: Exception) {
            return command
        }
        if (parts.isEmpty()) return command
        return parts.firstOrNull { token ->
            ShellHookConstants.SCRIPT_EXTENSIONS.any { token.lowercase().endsWith(it) }
        } ?: parts.firstOrNull { "/" in it || it.startsWith("~") } ?: parts[0]
    }
}

/**
 * Command line ko argv me todo (asal `split_command_line` ka chhota
 * roop — quotes + backslash escape; shlex nahi, taaki Windows path
 * backslash kha na jaye). Galat quote par IllegalArgumentException.
 */
fun splitCommandLine(command: String): List<String> {
    val out = mutableListOf<String>()
    val current = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escaped = false
    var hasToken = false
    for (ch in command) {
        when {
            escaped -> {
                current.append(ch)
                escaped = false
            }
            ch == '\\' && !inSingle -> escaped = true
            ch == '\'' && !inDouble -> inSingle = !inSingle
            ch == '"' && !inSingle -> inDouble = !inDouble
            ch.isWhitespace() && !inSingle && !inDouble -> {
                if (hasToken || current.isNotEmpty()) {
                    out.add(current.toString())
                    current.clear()
                    hasToken = false
                }
            }
            else -> {
                current.append(ch)
                hasToken = true
            }
        }
    }
    if (inSingle || inDouble) throw IllegalArgumentException("unbalanced quotes in command: $command")
    if (hasToken || current.isNotEmpty()) out.add(current.toString())
    return out
}

/**
 * Shell-hook registration ka Android verdict — asal
 * `register_from_config` ka saathi.
 *
 * `command:` entries parse hokar wapas milti hain (list/doctor ke
 * liye), par **koi callback darj nahi hota aur koi process nahi
 * chalta**: Android par shell hai hi nahi, isliye `command` kabhi
 * execute nahi ho sakta. Chalne wale hooks [HookBus] par Kotlin
 * callbacks hain — wahi event, wahi wire-shape jawab.
 */
object ShellHookSupport {

    /** Parsed specs + Android par na chalne ki wajah (har spec ke liye). */
    data class Registration(
        val specs: List<ShellHookSpec>,
        val unsupportedReason: String =
            "Shell hooks cannot execute on Android (no shell); " +
                "register Kotlin callbacks on HookBus for the same events instead."
    )

    fun registerFromConfig(config: JsonObject?): Registration {
        val specs = parseHooksConfig(config)
        for (spec in specs) {
            Log.w(TAG, "shell hook NOT registered (Android has no shell): ${spec.event} -> ${spec.command}")
        }
        return Registration(specs)
    }
}

private const val TAG = "ShellHooks"
