package cronScriptTest

import com.hermes.agent.cron.CronScriptRunner
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Cron script oracle test — Kotlin vs asal Python.
 *
 * Cross-compare (CASE lines, compare.py se milti hain):
 * - resolveScriptPath — asal `_resolve_script_path` ke khilaf (12 cases)
 * - parseWakeGate — asal `_parse_wake_gate` ke khilaf (13 cases)
 * - prependContextBlock — asal `_prepend_context_block` ke khilaf (2 cases)
 *
 * Kotlin-only checks (kt_ lines — Android/VM farak, jaan-bujh kar):
 * - scriptArgv / resolveCronInterpreter — asal interpreter Python
 *   maangta hai, Android roop sh/bash; .sh VM par /system/bin/sh na
 *   hone se "shell not found" deta hai (phone par hota hai)
 * - runScript — asal `_run_job_script` ka live execution (fake `sh`
 *   interpreter se, .txt script par — VM par /system/bin/sh nahi hai)
 * - `~user/x.sh` — Kotlin "invalid" kehta hai, Python (POSIX
 *   expanduser, unknown user waisa ka waisa) "not found" — Kotlin
 *   sakht hai, yahi uska contract hai
 *
 * Normalization (dono taraf ek jaisi — oracle.py me bhi wahi):
 * - tmp root → "<ROOT>"
 * - literal NUL byte → "\x00" (Python repr jaisa)
 * - not-found sandesh se " with `hermes cron edit`" hataya jata hai
 *   (CLI tail — Android par CLI hai hi nahi, Kotlin ne hata diya)
 */

private val json = Json

private fun caseOut(tag: String, payload: JsonObject) {
    println("CASE|$tag|${json.encodeToString(JsonObject.serializer(), payload)}")
}

private fun check(name: String, ok: Boolean, detail: String = "") {
    println("kt_$name|${if (ok) "PASS" else "FAIL"}${if (detail.isNotEmpty()) "|$detail" else ""}")
}

private lateinit var root: String

/** Dono taraf ek jaisa normalization (oracle.py: norm()). */
private fun norm(msg: String): String {
    return msg.replace(root, "<ROOT>")
        .replace("\u0000", "\\x00")
        .replace(" with `hermes cron edit`", "")
}

private fun kindOf(msg: String?): String {
    if (msg == null) return "ok"
    return when {
        msg.startsWith("Blocked: script path contains a NUL byte") -> "nul"
        msg.startsWith("Blocked: script path is not a valid filesystem path") -> "invalid"
        msg.startsWith("Blocked: script path resolves outside") -> "outside"
        msg.startsWith("Script not found") -> "not_found"
        msg.startsWith("Script path is not a file") -> "not_file"
        else -> "other:$msg"
    }
}

private fun resolveCase(runner: CronScriptRunner, tag: String, input: String) {
    val (path, err) = runner.resolveScriptPath(input)
    caseOut(tag, buildJsonObject {
        put("ok", path != null)
        put("kind", kindOf(err))
        put("msg", if (err == null) JsonNull else JsonPrimitive(norm(err)))
        put("name", if (path == null) JsonNull else JsonPrimitive(path.name))
    })
}

fun main() {
    val tmp = Files.createTempDirectory("cron-script-test-").toFile()
    root = tmp.path
    val home = File(tmp, "home").apply { mkdirs() }
    val scriptsDir = File(home, "cron/scripts").apply { mkdirs() }
    File(scriptsDir, "ok.sh").writeText("#!/bin/sh\necho hi\n")
    val sub = File(scriptsDir, "sub").apply { mkdirs() }
    File(sub, "inner.sh").writeText("echo inner\n")
    File(home, "other.sh").writeText("echo other\n")
    // Symlink bahar + symlink andar.
    try {
        Files.createSymbolicLink(
            File(scriptsDir, "link_out.sh").toPath(),
            File("/etc/hostname").toPath()
        )
    } catch (ignored: Exception) {
    }
    try {
        Files.createSymbolicLink(
            File(scriptsDir, "link_in.sh").toPath(),
            File(scriptsDir, "ok.sh").toPath()
        )
    } catch (ignored: Exception) {
    }
    // Fake `sh` interpreter — home ke andar, naam sh, /bin/sh ki taraf
    // (taaki "~/" wala rasta bhi jaancha ja sake). Symlink NAHI — dash
    // ki COPY hai: canonical naam bhi "sh" rehta hai (symlink hota toh
    // canonical "dash" banta aur interpreter reject hota).
    val fakeBin = File(home, "fakebin").apply { mkdirs() }
    val fakeSh = File(fakeBin, "sh")
    try {
        Files.copy(File("/bin/sh").toPath(), fakeSh.toPath())
        fakeSh.setExecutable(true)
    } catch (ignored: Exception) {
        fakeSh.writeText("#!/bin/sh\n")
        fakeSh.setExecutable(true)
    }
    // mksh case: `sh` naam ka symlink, target `mksh` naam ki copy —
    // phone par /system/bin/sh aisa hi hota hai; dono naam shell jaisi.
    val mkshFile = File(fakeBin, "mksh")
    try {
        Files.copy(File("/bin/sh").toPath(), mkshFile.toPath())
        mkshFile.setExecutable(true)
    } catch (ignored: Exception) {
    }
    val fakeBin2 = File(home, "fakebin2").apply { mkdirs() }
    val mkshLink = File(fakeBin2, "sh")
    try {
        Files.createSymbolicLink(mkshLink.toPath(), mkshFile.toPath())
    } catch (ignored: Exception) {
    }

    val runner = CronScriptRunner(scriptsDir = scriptsDir, appFilesDir = home)

    // ---- resolveScriptPath (cross-compare) ----
    resolveCase(runner, "rsp_ok_rel", "ok.sh")
    resolveCase(runner, "rsp_ok_sub", "sub/inner.sh")
    resolveCase(runner, "rsp_ok_abs", File(scriptsDir, "ok.sh").path)
    resolveCase(runner, "rsp_ok_tilde", "~/cron/scripts/ok.sh")
    resolveCase(runner, "rsp_missing", "missing.sh")
    resolveCase(runner, "rsp_traversal", "../escape.sh")
    resolveCase(runner, "rsp_abs_outside", "/etc/hostname")
    resolveCase(runner, "rsp_tilde_outside", "~/other.sh")
    resolveCase(runner, "rsp_nul", "a\u0000b.sh")
    resolveCase(runner, "rsp_dir", "sub")
    resolveCase(runner, "rsp_symlink_out", "link_out.sh")
    resolveCase(runner, "rsp_symlink_in", "link_in.sh")
    resolveCase(runner, "rsp_tilde_root", "~")
    resolveCase(runner, "rsp_empty", "")

    // ---- parseWakeGate (cross-compare) ----
    val gateCases = listOf(
        "gate_empty" to "",
        "gate_blank" to "   \n  ",
        "gate_false" to "hello\n{\"wakeAgent\": false}",
        "gate_false_trail" to "{\"wakeAgent\": false}\n\n",
        "gate_true" to "{\"wakeAgent\": true}",
        "gate_false_not_last" to "{\"wakeAgent\": false}\nmore text",
        "gate_not_json" to "not json",
        "gate_array" to "[1,2]",
        "gate_zero" to "{\"wakeAgent\": 0}",
        "gate_str_false" to "{\"wakeAgent\": \"false\"}",
        "gate_other_key" to "{\"other\": 1}",
        "gate_false_spaces" to "line1\n{\"wakeAgent\": false}   ",
        "gate_false_compact" to "{\"wakeAgent\":false}"
    )
    for ((tag, input) in gateCases) {
        caseOut(tag, buildJsonObject { put("wake", CronScriptRunner.parseWakeGate(input)) })
    }

    // ---- prependContextBlock (cross-compare) ----
    val blockCases = listOf(
        "block_ok" to Triple("Do the thing", "Script Output", "The following data was collected by a pre-run script. Use it as context for your analysis."),
        "block_err" to Triple("Report it", "Script Error", "The data-collection script failed. Report this to the user.")
    )
    for ((tag, triple) in blockCases) {
        val (prompt, heading, intro) = triple
        val body = "line one\nline two"
        caseOut(tag, buildJsonObject {
            put("text", CronScriptRunner.prependContextBlock(prompt, heading, intro, body))
        })
    }

    // ---- scriptArgv / resolveCronInterpreter (Kotlin-only) ----
    val okFile = File(scriptsDir, "ok.sh")
    val (argvSh, _, errSh) = runner.scriptArgv(okFile, null)
    check("sh_noshell", argvSh == null && (errSh ?: "").contains("shell not found"),
        errSh ?: "no error")
    val txtScript = File(scriptsDir, "run.txt").apply { writeText("echo hi\n") }
    val (argvTxt, _, errTxt) = runner.scriptArgv(txtScript, fakeSh.path)
    // resolveCronInterpreter canonical karta hai — copy ki canonical
    // bhi wahi file hai, isliye argv me fakeSh ka path aata hai.
    check("txt_interp", argvTxt == listOf(fakeSh.path, txtScript.path), errTxt ?: argvTxt.toString())
    val (_, _, errTxtNo) = runner.scriptArgv(txtScript, null)
    check("txt_nointerp", (errTxtNo ?: "").contains("Python Android par nahi hai"), errTxtNo ?: "")
    val (interpRel, errRel) = runner.resolveCronInterpreter("sh")
    check("interp_relative", interpRel == null && (errRel ?: "").contains("must be an absolute"),
        errRel ?: "")
    val (interpMissing, errMissing) = runner.resolveCronInterpreter("/tmp/nope-xyz/sh")
    check("interp_missing", interpMissing == null && (errMissing ?: "").contains("not found"),
        errMissing ?: "")
    val (interpNotSh, errNotSh) = runner.resolveCronInterpreter("/usr/bin/python3")
    check("interp_notsh", interpNotSh == null && (errNotSh ?: "").contains("must be a shell"),
        errNotSh ?: "")
    val (interpOk, errOk) = runner.resolveCronInterpreter(fakeSh.path)
    check("interp_ok", interpOk != null && errOk == null, errOk ?: interpOk ?: "")
    val (interpTilde, errTilde) = runner.resolveCronInterpreter("~/fakebin/sh")
    // Canonical path symlink ko /bin/sh bana deta hai — dono roop sahi hain.
    check("interp_tilde", interpTilde != null && errTilde == null,
        errTilde ?: interpTilde ?: "")
    val (interpMksh, errMksh) = runner.resolveCronInterpreter(mkshLink.path)
    check("interp_mksh_symlink", interpMksh != null && errMksh == null,
        errMksh ?: interpMksh ?: "")
    val shAsPython = File(fakeBin, "python3").apply {
        try {
            Files.copy(File("/bin/sh").toPath(), toPath())
            setExecutable(true)
        } catch (ignored: Exception) {
        }
    }
    val (_, errShPython) = runner.resolveCronInterpreter(shAsPython.path)
    check("interp_python_name", errShPython != null &&
        (errShPython ?: "").contains("must be a shell"),
        errShPython ?: "accepted?!")
    val (_, errTildeUser) = runner.resolveScriptPath("~nosuchuser/x.sh")
    check("tilde_user_invalid", (errTildeUser ?: "").contains("not a valid filesystem path"),
        errTildeUser ?: "")

    // ---- runScript live (Kotlin-only, fake sh interpreter) ----
    runBlocking {
        val okTxt = File(scriptsDir, "run_ok.txt").apply { writeText("echo hello-world\n") }
        val r1 = runner.runScript("run_ok.txt", interpreter = fakeSh.path)
        check("run_ok", r1.success && r1.output == "hello-world", "${r1.success}|${r1.output}")

        val exitTxt = File(scriptsDir, "run_exit3.txt").apply {
            writeText("echo out\necho err 1>&2\nexit 3\n")
        }
        val r2 = runner.runScript("run_exit3.txt", interpreter = fakeSh.path)
        check("run_exit3", !r2.success &&
            r2.output == "Script exited with code 3\nstderr:\nerr\nstdout:\nout",
            r2.output.replace("\n", "\\n"))

        // Shell-builtin loop (koi external binary nahi — CronScriptRunner
        // env PATH Android wala deta hai, VM par `sleep` usme nahi hai).
        val sleepTxt = File(scriptsDir, "run_sleep.txt").apply { writeText("while true; do :; done\n") }
        val r3 = runner.runScript("run_sleep.txt", interpreter = fakeSh.path, timeoutSeconds = 1)
        check("run_timeout", !r3.success && r3.output.startsWith("Script timed out after 1s: "),
            r3.output)

        val r4 = runner.runScript("nope-missing.txt", interpreter = fakeSh.path)
        check("run_missing", !r4.success && r4.output.startsWith("Script not found:"),
            r4.output.take(60))

        val blankTxt = File(scriptsDir, "run_blank.txt").apply { writeText("true\n") }
        val r5 = runner.runScript("run_blank.txt", interpreter = fakeSh.path)
        check("run_blank", r5.success && r5.output == "", "${r5.success}|${r5.output}")

        val trimTxt = File(scriptsDir, "run_trim.txt").apply { writeText("printf '  hi  \\n'\n") }
        val r6 = runner.runScript("run_trim.txt", interpreter = fakeSh.path)
        check("run_trim", r6.success && r6.output == "hi", "${r6.success}|${r6.output}")
    }

    println("ALL-KT-CHECKS-DONE")
}
