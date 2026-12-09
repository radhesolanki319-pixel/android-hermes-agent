package com.hermes.agent.tools.environments

/**
 * Bash session-snapshot scripting — PARITY_LIST §6c: "SSH environment".
 *
 * Asal roop: `tools/environments/base_session_env.py` (pure string builders:
 * CWD marker, `export -p` dump, `init_session` bootstrap, per-command wrapper).
 * Yaha akshar-ba-akshar port hai — shell script text Kotlin se bhi wahi banta hai.
 *
 * Asal niyam (yaha bhi):
 * - Bridged per-session vars (HERMES_SESSION_*, HERMES_UI_SESSION_ID, ...) snapshot
 *   me KABHI nahi aate — woh har command par taaza inject hote hain.
 * - Snapshot publish atomic hai (mktemp + mv), taaki concurrent `source` aadhi file na padhe.
 * - CWD marker `__HERMES_CWD_<session>__` wrapper ke aakhir me `pwd -P` chhaapta hai.
 */

/** Shell env naam ka regex (`base_session_env._SHELL_ENV_NAME_RE`). */
val SHELL_ENV_NAME_RE: Regex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

/** Snapshot se hamesha hataye jaane wale declare lines ka pattern (contract). */
const val SNAPSHOT_EXCLUDED_ENV_REGEX: String =
    "^declare -x (HERMES_SESSION_|HERMES_UI_SESSION_ID|HERMES_CRON_AUTO_DELIVER_|" +
        "HERMES_CRON_SESSION|HERMES_BROWSER_CONTROL_|HERMES_DELEGATED_CHILD_CONTEXT|" +
        "HERMES_RPC_|HERMES_KERNEL_DIR)"

/** mktemp template suffix + us temp path ko pakadne wala shell variable. */
const val SNAP_TMP_SUFFIX: String = ".tmp.XXXXXXXXXX"
const val SNAP_TMP: String = "\"\$__hermes_snap_tmp\""

fun cwdMarker(sessionId: String): String = "__HERMES_CWD_${sessionId}__"

fun cwdMarkerPrintf(marker: String): String =
    "printf '\\n${marker}%s${marker}\\n' \"\$(pwd -P)\""

/**
 * `export -p` ko [tmpPath] me dump karne wala shell snippet — per-session bridged vars
 * aur [excludedNames] pehle subshell me `unset` hote hain (line-based grep unsafe hai:
 * bash 3.2 newline wali value ko multi-line `declare -x` block chhaapta hai).
 */
fun exportDumpExcludingSessionVars(tmpPath: String, excludedNames: Iterable<String> = emptyList()): String {
    val safeNames = excludedNames.filter { it.isNotEmpty() }.toSet()
    val extraUnset = safeNames.sorted().joinToString("") { " ${shellQuote(it)}" }
    return "{ ( unset \${!HERMES_SESSION_*} \${!HERMES_CRON_AUTO_DELIVER_*} " +
        "\${!HERMES_BROWSER_CONTROL_*} " +
        "AI_AGENT HERMES_AGENT " +
        "HERMES_DELEGATED_CHILD_CONTEXT HERMES_CRON_SESSION " +
        "\${!HERMES_RPC_*} HERMES_KERNEL_DIR " +
        "HERMES_UI_SESSION_ID${extraUnset} 2>/dev/null; " +
        "export -p; ) || true; } " +
        "> $tmpPath"
}

/**
 * Login-shell bootstrap: env/functions/aliases ko snapshot file me capture karta hai.
 * Atomic publish (mktemp + mv). Aakhir me `cd` configured cwd par wapas jaata hai.
 */
fun snapshotBootstrapScript(
    quotedCwd: String,
    quotedSnap: String,
    snapTmpTemplate: String,
    excludedNames: Iterable<String>,
    cwdMarker: String,
): String {
    return "umask 077\n" +
        "__hermes_snap_tmp=\$(mktemp $snapTmpTemplate) || exit 1\n" +
        "${exportDumpExcludingSessionVars(SNAP_TMP, excludedNames)}\n" +
        "__hermes_fns=\$(declare -F | awk '{print \$3}' | grep -vE '^_[^_]') || true\n" +
        "[ -n \"\$__hermes_fns\" ] && declare -f \$__hermes_fns >> $SNAP_TMP 2>/dev/null || true\n" +
        "alias -p >> $SNAP_TMP\n" +
        "echo 'shopt -s expand_aliases' >> $SNAP_TMP\n" +
        "echo 'set +e' >> $SNAP_TMP\n" +
        "echo 'set +u' >> $SNAP_TMP\n" +
        "mv -f $SNAP_TMP $quotedSnap || rm -f $SNAP_TMP\n" +
        "builtin cd -- $quotedCwd 2>/dev/null || true\n" +
        "${cwdMarkerPrintf(cwdMarker)}\n"
}

/**
 * Profile-scoped passthrough vars ko snapshot source se pehle bachane aur baad me
 * wapas lane (ya unset karne) wali shell lines. Values env memory me rehti hain,
 * command string me kabhi nahi aati.
 */
fun passthroughSaveRestore(names: Iterable<String>): Pair<List<String>, List<String>> {
    val save = mutableListOf<String>()
    val restore = mutableListOf<String>()
    for (name in names) {
        val marker = "_HERMES_RUNTIME_PASSTHROUGH_$name"
        val present = "${marker}_PRESENT"
        val value = "${marker}_VALUE"
        save += "$present=\${$name+x}"
        save += "$value=\${$name-}"
        restore += "if [ \"\$$present\" = x ]; then export $name=\"\$$value\"; else unset $name; fi"
        restore += "unset $present $value"
    }
    return save to restore
}

/**
 * Per-command bash script: snapshot source karo, cd karo, chalao, env dobara dump karo,
 * CWD marker chhaapo. `source` ka stdout /dev/null jata hai (macOS bash 3.2 kabhi
 * `declare -x` lines echo karta hai).
 */
fun wrapCommandScript(
    command: String,
    quotedCwd: String,
    quotedSnap: String,
    snapTmpTemplate: String,
    passthroughNames: Iterable<String>,
    snapshotReady: Boolean,
    cwdMarker: String,
): String {
    val escaped = command.replace("'", "'\\''")
    val (save, restore) = passthroughSaveRestore(passthroughNames)
    val parts = mutableListOf<String>()
    parts += save
    if (snapshotReady) {
        parts += "source $quotedSnap >/dev/null 2>&1 || true"
    }
    parts += restore
    parts += "export AI_AGENT=\"\${AI_AGENT:-hermes-agent}\" HERMES_AGENT=\"\${HERMES_AGENT:-true}\""
    parts += "export GIT_PAGER=\"\${GIT_PAGER:-cat}\" PAGER=\"\${PAGER:-cat}\""
    parts += "builtin cd -- $quotedCwd || exit 126"
    parts += "eval '$escaped'"
    parts += "__hermes_ec=\$?"
    parts += "umask 077"
    if (snapshotReady) {
        parts += "__hermes_snap_tmp=\$(mktemp $snapTmpTemplate) && " +
            "{ ${exportDumpExcludingSessionVars(SNAP_TMP, passthroughNames)} " +
            "&& mv -f $SNAP_TMP $quotedSnap; } " +
            "2>/dev/null || rm -f $SNAP_TMP 2>/dev/null || true"
    }
    parts += cwdMarkerPrintf(cwdMarker)
    parts += "exit \$__hermes_ec"
    return parts.joinToString("\n")
}

/**
 * Aakhri `marker<path>marker` jode ko [output] me dhoondho.
 * `(cwd_path_or_null, marker-line ke bina output)` lautata hai, ya null jab poora joda na mile.
 * Stripped span wrapper ke inject kiye `\n` se marker line ke aakhir tak chalta hai.
 */
fun splitCwdMarker(output: String, marker: String): Pair<String?, String>? {
    val last = output.lastIndexOf(marker)
    if (last == -1) return null
    val searchStart = maxOf(0, last - 4096) // CWD path 4KB se bada nahi hota
    val first = output.lastIndexOf(marker, last - 1)
    if (first == -1 || first < searchStart || first == last) return null
    val cwdPath = output.substring(first + marker.length, last).trim().ifEmpty { null }
    var lineStart = output.lastIndexOf('\n', first - 1)
    if (lineStart == -1) lineStart = first
    val lineEndIdx = output.indexOf('\n', last + marker.length)
    val lineEnd = if (lineEndIdx != -1) lineEndIdx + 1 else output.length
    return cwdPath to (output.substring(0, lineStart) + output.substring(lineEnd))
}

/**
 * Python `shlex.quote` jaisa — safe chars waisa hi, baaki single quotes me
 * (andar wala `'` -> `'"'"'`).
 */
fun shellQuote(s: String): String {
    if (s.isEmpty()) return "''"
    if (s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '@' || it == '%' || it == '+' || it == '=' || it == ':' || it == ',' || it == '.' || it == '/' || it == '-' }) {
        return s
    }
    return "'" + s.replace("'", "'\"'\"'") + "'"
}

/** Python `shlex.join` jaisa — har word ko quote karke space se jodo. */
fun shellJoin(words: Iterable<String>): String = words.joinToString(" ") { shellQuote(it) }
