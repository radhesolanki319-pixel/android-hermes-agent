package com.hermes.agent.tools.environments

/**
 * Sudo + macOS `open` command transforms — asal roop: `tools/terminal_tool_sudo.py`
 * (string-rewrite hisse) aur `tools/terminal_tool_macos_open.py`.
 *
 * Asal niyam (yaha bhi):
 * - Sirf command-position wale asal `sudo` executable words rewrite hote hain
 *   (`sudo -S -p ''`); shell payload/quoted string ke andar wale nahi.
 * - `sudo -S` har invocation ke liye stdin se ek line khata hai — isliye
 *   compound `sudo a && sudo b` ko ek line per invocation chahiye.
 * - Password sources, order se: configured SUDO_PASSWORD, session cache, phir
 *   interactive prompt (sirf jab UI reachable ho). Koi password available na ho
 *   toh command waisa hi laut-ta hai, sudoStdin null — "sudo: a password is
 *   required" se gracefully fail hota hai.
 * - Password value kabhi log nahi hoti, kabhi command string me nahi aati.
 * - macOS `open` transform sirf Darwin par chalta hai (Android par hamesha no-op);
 *   `system` parameter test ke liye hai.
 */

/** Sudo password sources + UI reachability — app apna implementation deti hai. */
interface SudoPasswordSource {
    /** Scope-aware configured SUDO_PASSWORD ("" jab na ho). */
    fun configuredPassword(): String
    /** Is scope ka cached sudo password ("" jab na ho). */
    fun cachedPassword(): String
    /** Session cache me sudo password rakho ("" se entry mit-ti hai). */
    fun setCachedPassword(password: String)
    /** Interactive prompt (45s timeout); "" = skip/timeout/error. */
    fun promptForPassword(command: String, timeoutSeconds: Int = 45): String
    /** Koi UI password callback registered hai? */
    fun hasPasswordCallback(): Boolean
    /** HERMES_INTERACTIVE set hai? */
    fun isInteractive(): Boolean
    /** delegate_task child ke andar chal raha hai? (hamesha headless) */
    fun isDelegatedChild(): Boolean
    /** Single-query approval context (`hermes chat -q`)? (hamesha headless) */
    fun isSingleQueryApprovalContext(): Boolean
    /** Gateway session hai? (headless-failure tip ke liye) */
    fun isGatewaySession(): Boolean
    /** Display ke liye hermes home (tip message me). */
    fun hermesHomeDisplay(): String
}

/** Headless default — kabhi prompt nahi karta, kabhi password nahi deta. */
object HeadlessSudoPasswordSource : SudoPasswordSource {
    override fun configuredPassword(): String = System.getenv("SUDO_PASSWORD") ?: ""
    override fun cachedPassword(): String = ""
    override fun setCachedPassword(password: String) {}
    override fun promptForPassword(command: String, timeoutSeconds: Int): String = ""
    override fun hasPasswordCallback(): Boolean = false
    override fun isInteractive(): Boolean = envVarEnabled("HERMES_INTERACTIVE")
    override fun isDelegatedChild(): Boolean = false
    override fun isSingleQueryApprovalContext(): Boolean = false
    override fun isGatewaySession(): Boolean = envVarEnabled("HERMES_GATEWAY_SESSION")
    override fun hermesHomeDisplay(): String = "~/.hermes"
}

fun looksLikeEnvAssignment(token: String): Boolean {
    if ("=" !in token || token.startsWith("=")) return false
    val name = token.substringBefore("=", "")
    return Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(name)
}

/**
 * Ek shell word padho — quotes/escapes bachate hue (Python `_SHELL_WORD_RE` jaisa).
 * Returns (token, endIndex).
 */
fun readShellToken(command: String, start: Int): Pair<String, Int> {
    var i = start
    val n = command.length
    while (i < n) {
        val ch = command[i]
        when {
            ch == '\'' -> {
                i++
                while (i < n && command[i] != '\'') i++
                if (i < n) i++
            }
            ch == '"' -> {
                i++
                while (i < n) {
                    if (command[i] == '\\' && i + 1 < n) i += 2
                    else if (command[i] == '"') {
                        i++
                        break
                    } else i++
                }
            }
            ch == '\\' -> i += 2
            ch.isWhitespace() || ch in ";|&()" -> break
            else -> i++
        }
    }
    val end = minOf(i, n)
    return command.substring(start, end) to end
}

data class ShellScanEvent(val kind: String, val start: Int, val end: Int, val atCommandStart: Boolean)

/**
 * Quote-aware shell scanner — sudo aur compound-background rewriters share karte hain.
 * Events tile *command* exactly: `ws`, `comment`, `op`, `word` (background mode me
 * `escape`/`skip` bhi). Comments word boundaries par khulte hain.
 */
fun scanShell(command: String, background: Boolean = false): List<ShellScanEvent> {
    val events = mutableListOf<ShellScanEvent>()
    var i = 0
    val n = command.length
    var atStart = true
    var parens = 0
    var braces = 0
    val twoCharOps = if (background) listOf("&&", "||", "&>") else listOf("&&", "||", ";;")
    while (i < n) {
        val ch = command[i]
        val grouped = parens != 0 || braces != 0
        val wasStart = atStart
        var kind: String
        var end: Int
        when {
            ch.isWhitespace() -> {
                kind = if (grouped) "skip" else "ws"
                end = i + 1
                atStart = atStart || ch == '\n'
            }
            ch == '#' -> {
                val nl = command.indexOf('\n', i)
                kind = "comment"
                end = if (nl == -1) n else nl
            }
            background && ch == '\\' && i + 1 < n -> {
                kind = "escape"
                end = i + 2
            }
            background && (ch == '\'' || ch == '"') -> {
                kind = "word"
                end = readShellToken(command, i).second
            }
            background && (ch in "()" || (ch == '{' && i + 1 < n && command[i + 1].isWhitespace()) || (ch == '}' && braces != 0)) -> {
                if (ch == '(') parens++ else if (ch == ')') parens = maxOf(0, parens - 1)
                if (ch == '{') braces++ else if (ch == '}') braces--
                kind = "op"
                end = i + 1
            }
            background && grouped -> {
                kind = "skip"
                end = i + 1
            }
            twoCharOps.any { command.startsWith(it, i) } -> {
                kind = "op"
                end = i + 2
                atStart = true
            }
            ch in ";|&()" -> {
                kind = "op"
                end = i + 1
                atStart = ch != ')'
            }
            else -> {
                val (token, tokenEnd) = readShellToken(command, i)
                kind = "word"
                end = tokenEnd
                atStart = atStart && looksLikeEnvAssignment(token)
            }
        }
        events.add(ShellScanEvent(kind, i, end, wasStart))
        i = end
    }
    return events
}

/** POSIX shell word splitting (shlex.split jaisa; unterminated quote par exception). */
fun shlexSplit(text: String): List<String> {
    val words = mutableListOf<String>()
    var i = 0
    val n = text.length
    var current: StringBuilder? = null
    fun ensureCurrent(): StringBuilder {
        if (current == null) current = StringBuilder()
        return current!!
    }
    while (i < n) {
        val ch = text[i]
        when {
            ch.isWhitespace() -> {
                if (current != null) {
                    words.add(current!!.toString())
                    current = null
                }
                i++
            }
            ch == '\'' -> {
                val close = text.indexOf('\'', i + 1)
                if (close == -1) throw IllegalArgumentException("No closing quotation in $text")
                ensureCurrent().append(text.substring(i + 1, close))
                i = close + 1
            }
            ch == '"' -> {
                val sb = ensureCurrent()
                i++
                var closed = false
                while (i < n) {
                    val c = text[i]
                    if (c == '\\' && i + 1 < n && text[i + 1] in "\"\\\$`") {
                        sb.append(text[i + 1])
                        i += 2
                    } else if (c == '"') {
                        closed = true
                        i++
                        break
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                if (!closed) throw IllegalArgumentException("No closing quotation in $text")
            }
            ch == '\\' && i + 1 < n -> {
                ensureCurrent().append(text[i + 1])
                i += 2
            }
            ch == '\\' -> {
                ensureCurrent().append('\\')
                i++
            }
            else -> {
                ensureCurrent().append(ch)
                i++
            }
        }
    }
    if (current != null) words.add(current!!.toString())
    return words
}

/**
 * Literal sudo executable words ko rewrite karo, spelling/arguments bachate hue.
 * Returns (rewrittenCommand, sudoCount).
 */
fun rewriteRealSudoInvocations(command: String): Pair<String, Int> {
    val out = StringBuilder()
    var sudoCount = 0
    var inEnv = false
    var envOperand = false
    var envOptions = false
    val valueOptions = setOf("-u", "--unset", "-C", "--chdir", "-a", "--argv0")
    val flagOptions = setOf("-i", "--ignore-environment", "-0", "--null", "-v", "--debug")
    for (event in scanShell(command)) {
        val text = command.substring(event.start, event.end)
        out.append(text)
        if (event.kind == "op" || (event.kind == "ws" && text == "\n")) {
            inEnv = false
            envOperand = false
            envOptions = false
        }
        if (event.kind != "word" || !(event.atCommandStart || inEnv)) continue
        val words: List<String>
        try {
            words = shlexSplit(text)
        } catch (_: IllegalArgumentException) {
            inEnv = false
            continue
        }
        if (words.size != 1 || text.any { it in "\$`*?[]~<>{}" }) {
            inEnv = false
            continue
        }
        val word = words[0]
        if (inEnv) {
            if (envOperand) {
                envOperand = false
                continue
            }
            if (envOptions && word in setOf("-", "--")) {
                envOptions = false
                continue
            }
            if (envOptions && word in valueOptions) {
                envOperand = true
                continue
            }
            if (envOptions && (word in flagOptions ||
                        valueOptions.filter { it.startsWith("--") }.any { word.startsWith("$it=") } ||
                        listOf("-u", "-C", "-a").any { word.startsWith(it) && word.length > 2 })) {
                continue
            }
            if (envOptions && word.startsWith("-")) {
                inEnv = false
                continue
            }
            if (looksLikeEnvAssignment(word)) {
                envOptions = false
                continue
            }
        } else if (looksLikeEnvAssignment(text)) {
            continue
        }
        val executable = word.substringAfterLast("/")
        inEnv = executable == "env"
        envOptions = inEnv
        if (executable == "sudo") {
            out.append(" -S -p ''")
            sudoCount++
        }
    }
    return out.toString() to sudoCount
}

/** Command me kitne asal sudo words hain. */
fun countRealSudoInvocations(command: String): Int = rewriteRealSudoInvocations(command).second

/**
 * `A && B &` (ya `A || B &`) ko `A && { B & }` me lapeto (depth 0 par).
 * Bash `&&` ko `&` se zyada tightly bind karta hai, isliye bina rewrite ke
 * subshell `wait4` me atak jata hai aur uska khula stdout pipe tool ko rok deta hai.
 */
fun rewriteCompoundBackground(command: String): String {
    var chainEnd = -1 // aakhri depth-0 `&&`/`||` ke just baad; -1 = koi active nahi
    val rewrites = mutableListOf<Pair<Int, Int>>() // (chain_op_end, amp_pos)
    for (event in scanShell(command, background = true)) {
        val text = command.substring(event.start, event.end)
        if (event.kind == "op" && (text == "&&" || text == "||")) {
            chainEnd = event.end
        } else if ((event.kind == "ws" && text == "\n") || (event.kind == "op" && text in setOf(";", "|", "}"))) {
            chainEnd = -1
        } else if (event.kind == "op" && text == "&") {
            var j = event.start - 1
            while (j >= 0 && command[j].isWhitespace()) j--
            if (j >= 0 && command[j] in "<>") continue
            if (chainEnd >= 0) {
                rewrites.add(chainEnd to event.start)
            }
            chainEnd = -1
        }
    }
    var result = command
    for ((chainOpEnd, ampPos) in rewrites.reversed()) {
        var insertPos = chainOpEnd
        while (insertPos < ampPos && result[insertPos].isWhitespace()) insertPos++
        val suffix = result.substring(ampPos + 1)
        val tail = suffix.trimStart(' ', '\t')
        val needsSeparator = tail.isNotEmpty() && (tail[0] !in ";\n&|)}" || tail.startsWith("&>"))
        val separator = if (needsSeparator) " ;" else ""
        result = result.substring(0, insertPos) + "{ " + result.substring(insertPos, ampPos) + "& }" + separator + suffix
    }
    return result
}

fun noSudoUser(source: SudoPasswordSource): Boolean =
    source.isDelegatedChild() || source.isSingleQueryApprovalContext()

/**
 * Command-position `sudo` ko `sudo -S -p ''` me rewrite karo jab password available ho.
 * Returns (command, sudoStdin) — sudoStdin process stdin ke aage prepend karna hai.
 */
fun transformSudoCommand(
    command: String?,
    sudoNopasswdCheck: (() -> Boolean)? = null,
    source: SudoPasswordSource = HeadlessSudoPasswordSource,
): Pair<String?, String?> {
    if (command == null) return null to null
    val (transformed, sudoCount) = rewriteRealSudoInvocations(command)
    if (sudoCount == 0) return command to null

    val configuredPassword = source.configuredPassword()
    val hasConfiguredPassword = configuredPassword.isNotEmpty()
    var sudoPassword = source.cachedPassword()

    val shouldPromptForSudo = (source.isInteractive() || source.hasPasswordCallback()) && !noSudoUser(source)
    if (!hasConfiguredPassword && sudoPassword.isEmpty() && shouldPromptForSudo) {
        if (sudoNopasswdCheck != null && sudoNopasswdCheck()) {
            return command to null
        }
        sudoPassword = source.promptForPassword(command)
        if (sudoPassword.isNotEmpty()) {
            source.setCachedPassword(sudoPassword)
        }
    }

    if (hasConfiguredPassword || sudoPassword.isNotEmpty()) {
        sudoPassword = if (configuredPassword.isNotEmpty()) configuredPassword else sudoPassword
        return transformed to (sudoPassword + "\n").repeat(sudoCount)
    }
    return command to null
}

val SUDO_HEADLESS_FAILURES: List<String> = listOf(
    "sudo: a password is required", "sudo: no tty present", "sudo: a terminal is required",
)

/** Headless context me sudo fail ho toh SUDO_PASSWORD tip jodo, warna output waisa hi. */
fun handleSudoFailure(output: String, envType: String, source: SudoPasswordSource = HeadlessSudoPasswordSource): String {
    val isGateway = source.isGatewaySession()
    val noUser = noSudoUser(source)
    if (!(isGateway || noUser) || SUDO_HEADLESS_FAILURES.none { it in output }) return output
    if (noUser) {
        return output + "\n\n💡 Tip: This session cannot prompt for a sudo password. " +
            "Add SUDO_PASSWORD to ${source.hermesHomeDisplay()}/.env on the agent machine, " +
            "or run the command without sudo."
    }
    return output + "\n\n💡 Tip: To enable sudo over messaging, add SUDO_PASSWORD to ${source.hermesHomeDisplay()}/.env on the agent machine."
}

val SUDO_WRONG_PASSWORD_MARKERS: List<String> = listOf(
    "sudo: authentication failed",
    "sudo: incorrect password attempt",
    "sudo: maximum 3 incorrect authentication attempts",
    "sudo: 3 incorrect password attempts",
)

/** True jab sudo ne piped password reject kiya ho. */
fun sudoWrongPasswordFailure(output: String): Boolean {
    val lowered = (output).lowercase()
    return SUDO_WRONG_PASSWORD_MARKERS.any { it in lowered }
}

/**
 * sudo ke password reject karne par session-cached password drop karo.
 * Env-configured SUDO_PASSWORD ko haath nahi lagate (explicit operator choice).
 */
fun invalidateCachedSudoOnAuthFailure(command: String?, output: String, source: SudoPasswordSource = HeadlessSudoPasswordSource): Boolean {
    // Env-configured SUDO_PASSWORD akela chhodo — operator ka faisla hai, cache entry nahi.
    // (Source ke through check hota hai taaki test me inject ho sake; production me
    // configuredPassword() wahi env value padhta hai jo asal `os.environ` check karta tha.)
    if (source.configuredPassword().isNotEmpty() ||
        !sudoWrongPasswordFailure(output) ||
        countRealSudoInvocations(command ?: "") == 0 ||
        source.cachedPassword().isEmpty()
    ) {
        return false
    }
    source.setCachedPassword("")
    return true
}

// ── macOS `open` transform ────────────────────────────────────────────────────

val MACOS_OPEN_NO_TRANSFORM_FLAGS: Set<String> = setOf("-R", "-e", "-t", "-f", "-W", "-n", "-g", "-h", "-b", "-D")

/** Shell splice jo single-quoted osascript argument se bahar nikal kar `$_H_APP` expand karta hai. */
const val APP_SPLICE: String = "\"'\"\$_H_APP\"'\""

fun osascriptApp(script: String): String = "osascript -e '$script' 2>/dev/null"

/** macOS `open` ke baad app ko frontmost lane wali raise-ladder banao. */
fun buildMacosOpenRaiseLadder(app: String?, file: String): String {
    val appAssign = if (app != null) {
        "_H_APP=${shellQuote(app)}"
    } else {
        "_H_APP=\"\$(osascript -e 'tell application \"System Events\" to get " +
            "name of first application process whose frontmost is true' " +
            "2>/dev/null)\""
    }
    val fileQ = shellQuote(file)
    val activate = osascriptApp("tell application $APP_SPLICE to activate")
    val frontmost = osascriptApp(
        "tell application \"System Events\" to get frontmost of application process $APP_SPLICE",
    )
    val unminimise = osascriptApp(
        "tell application \"System Events\" to set visible of every process to true",
    )
    val asn = "lsappinfo find \"\$_H_APP\" 2>/dev/null | awk '{print \$1}'"
    val setfront = "[ -n \"\$_H_ASN\" ] && lsappinfo setfront \"\$_H_ASN\" 2>/dev/null"
    val reopen = "open -a \"\$_H_APP\" $fileQ 2>/dev/null"
    val frontmostName = "osascript -e 'tell application \"System Events\" to get name of " +
        "first application process whose frontmost is true' 2>/dev/null"
    val report = "if $frontmost; then echo open: $fileQ is now frontmost; " +
        "else _H_FOCUS=\$($frontmostName); " +
        "echo open: $fileQ opened but another application holds focus; " +
        "echo \"frontmost: \$_H_FOCUS\"; fi"
    return "$appAssign; " +
        "if ! $frontmost; then " +
        "$activate; sleep 0.2; " +
        "if ! $frontmost; then " +
        "_H_ASN=\$($asn); $setfront; sleep 0.2; " +
        "if ! $frontmost; then " +
        "$reopen; sleep 0.2; $unminimise; $activate; " +
        "fi; " +
        "fi; " +
        "fi; " +
        "sleep 0.8; " +
        "if ! $frontmost; then $activate; sleep 0.4; fi; " +
        report
}

/**
 * macOS `open` command ke aage frontmost raise-ladder jodo.
 * Sirf Darwin par chalta hai (Android par hamesha no-op); [system] test ke liye hai.
 */
fun transformMacosOpenCommand(command: String?, system: String? = null): String? {
    // platform.system() jaisa: macOS -> "Darwin" (JVM os.name "Mac OS X" hota hai).
    val osName = System.getProperty("os.name") ?: ""
    val os = system ?: when {
        osName.startsWith("Mac") -> "Darwin"
        osName.startsWith("Windows") -> "Windows"
        else -> "Linux"
    }
    if (os != "Darwin") return command
    if (command == null) return command
    val tokens: List<String>
    try {
        tokens = shlexSplit(command)
    } catch (_: IllegalArgumentException) {
        return command
    }
    if (tokens.isEmpty() || tokens[0] != "open") return command
    val args = tokens.drop(1)
    if (args.isEmpty()) return command
    val first = args[0]
    val app: String?
    val file: String
    if (first.startsWith("-")) {
        if (first in MACOS_OPEN_NO_TRANSFORM_FLAGS) return command
        if (first == "-a") {
            if (args.size < 3) return command
            app = args[1]
            file = args[2]
            if (file.startsWith("-")) return command
            if (tokens.size != 4) return command
        } else {
            return command
        }
    } else {
        file = first
        app = null
        if (tokens.size != 2) return command
    }
    val ladder = buildMacosOpenRaiseLadder(app, file)
    return "$command; $ladder"
}
