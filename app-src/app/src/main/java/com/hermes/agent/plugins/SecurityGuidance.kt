package com.hermes.agent.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.regex.Pattern

/**
 * Security-guidance plugin — PARITY_LIST §12.
 *
 * Asal roop: `plugins/security-guidance/` (`__init__.py` + `patterns.py`,
 * Apache-2.0 fork Anthropic ke claude-plugins-official se) — file-write
 * tools (`write_file` / `patch` / `skill_manage`) ke content ko 25
 * known-dangerous patterns se scan karke tool result par `⚠️ Security
 * guidance` block lagata hai; file phir bhi likhi jati hai, model agle
 * turn me khud sudhaarta hai. Warn (block nahi) default hai, kyunki
 * patterns ke false positives hote hain (`eval(` tokenizer me, ECB
 * test fixture me).
 *
 * Android roop ke niyam (pakka):
 * - **25 rules akshar-ba-akshar** — `patterns.py` ke saare rules
 *   (regex / substrings / path_filter / path_check) + reminders
 *   verbatim. Regex Java engine par hain (`UNICODE_CHARACTER_CLASS`
 *   ke saath — Python `re` jaisa Unicode `\b`/`\d`/`\w`).
 * - **Do hooks, asal jaisi** — `preToolCall` (block mode:
 *   `SECURITY_GUIDANCE_BLOCK=1` par write refuse) aur
 *   `transformToolResult` (warn mode: result string ke aakhir me
 *   warning block). Error results decorate nahi hote (asal JSON
 *   check: dict ho, "error" ho, len <= 2).
 * - **Env flags** — `SECURITY_GUIDANCE_DISABLE=1` kill switch,
 *   `SECURITY_GUIDANCE_BLOCK=1` block mode; truthy set asal jaisa
 *   {"1","true","yes","on"} (case-insensitive). Android par env
 *   `System.getenv` se padha jata hai (constructor override test ke
 *   liye).
 * - **Android badlav (zaroori):** asal warn hook result STRING ke
 *   aakhir me markdown jodta hai — app me tool result JSON hota hai
 *   aur `ToolGuardrails.fileMutationResultLanded` use strict-parse
 *   karta hai (JSON tootta toh mutation tracking toot-ti). Isliye
 *   file tools `decorateJsonResult` istemal karte hain: warning block
 *   `"security_guidance"` field ke roop me JSON ke andar jata hai —
 *   JSON valid rehta hai, model ko warning phir bhi dikhta hai.
 *   `transformToolResult` (asal string-append) oracle ke liye aur
 *   non-JSON results ke liye maujood hai.
 * - **Wiring** — `SecurityGuidance.shared` (CheckpointManager.shared
 *   jaisa) HermesApp set karta hai; `FileTools` (write_file/patch)
 *   aur `SkillManageTool` dono hooks ko call karte hain; manifest
 *   `bundledPluginManifests()` me darj hai.
 * - **Jaani hui seema:** 256 KB se bada content scan nahi hota (asal
 *   `_MAX_SCAN_BYTES`); `skill_manage` ki wiring `SkillManageTool`
 *   ke guarded-write flow ke saath hai (engine ka `scanArgs` use
 *   samarthan karta hai).
 */

data class SecurityGuidanceConfig(
    val disabled: Boolean = false,
    val block: Boolean = false
) {
    companion object {
        private val TRUTHY = setOf("1", "true", "yes", "on")

        /** Asal `_env_flag` — env var se config. */
        fun fromEnv(
            getenv: (String) -> String? = { System.getenv(it) }
        ): SecurityGuidanceConfig = SecurityGuidanceConfig(
            disabled = getenv("SECURITY_GUIDANCE_DISABLE")?.lowercase() in TRUTHY,
            block = getenv("SECURITY_GUIDANCE_BLOCK")?.lowercase() in TRUTHY
        )
    }
}

data class SecurityFinding(val ruleName: String, val reminder: String)

/**
 * Ek rule — asal `_rule(...)` dict ka Kotlin roop. `regex` null ho toh
 * sirf substrings dekhte hain; `pathFilter` content rules ko file type
 * par gate karta hai; `pathCheck` sirf path par chalta hai (content
 * kabhi nahi dekhta).
 */
data class SecurityGuidanceRule(
    val ruleName: String,
    val reminder: String,
    val substrings: List<String> = emptyList(),
    val regex: Pattern? = null,
    val pathFilter: ((String) -> Boolean)? = null,
    val pathCheck: ((String) -> Boolean)? = null
)

private val JS_EXTS = listOf(".js", ".jsx", ".ts", ".tsx", ".mjs", ".cjs", ".mts", ".cts", ".vue", ".svelte")
private val PY_EXTS = listOf(".py", ".pyi", ".ipynb")
private val DOC_EXTS = listOf(".md", ".mdx", ".txt", ".rst", ".json", ".yaml", ".yml")

private val JS_ONLY: (String) -> Boolean = { path -> JS_EXTS.any { path.endsWith(it) } }
private val PY_ONLY: (String) -> Boolean = { path -> PY_EXTS.any { path.endsWith(it) } }
private val NOT_DOCS: (String) -> Boolean = { path -> DOC_EXTS.none { path.endsWith(it) } }

// Android ICU Pattern already uses Unicode character classes by default
// and throws IllegalArgumentException for Pattern.UNICODE_CHARACTER_CLASS.
private val UNICODE_CHAR_CLASS_FLAG: Int = try {
    Pattern.compile("a", Pattern.UNICODE_CHARACTER_CLASS)
    Pattern.UNICODE_CHARACTER_CLASS
} catch (_: Throwable) {
    0
}

/** Python `re` jaisa Unicode word/boundary vyavhaar (Java default ASCII hota hai). */
private fun sgRegex(pattern: String): Pattern =
    Pattern.compile(pattern, UNICODE_CHAR_CLASS_FLAG)

private const val UNSAFE_DESERIALIZATION_REMINDER = """⚠️ Security Warning: Loading pickle data (or equivalents: cPickle, cloudpickle, dill, marshal, shelve, joblib, pandas.read_pickle, numpy with allow_pickle=True) from untrusted sources allows arbitrary code execution.

For simple data, prefer JSON or msgspec. For typed objects, prefer a schema-validated deserializer (msgspec.Struct, pydantic, marshmallow) that constructs only declared types.

If this is safe or is explicitly needed, briefly document that in a comment before continuing."""

private const val UNSAFE_YAML_LOAD_REMINDER = """⚠️ Security Warning: yaml.load() / yaml.unsafe_load() execute arbitrary Python via !!python/object tags.

Use yaml.safe_load() if the file only contains simple data structures (dicts, lists, strings, numbers). If you need typed objects, parse with safe_load and validate the result against a schema (pydantic, msgspec, marshmallow) — never use a custom Loader that constructs arbitrary types."""

private const val UNSAFE_TORCH_LOAD_REMINDER = """⚠️ Security Warning: torch.load() defaults to weights_only=False, which unpickles arbitrary Python objects and allows arbitrary code execution.

If the file only contains tensors and simple data structures, pass weights_only=True (or set TORCH_FORCE_WEIGHTS_ONLY_LOAD=1)."""

private val GITHUB_ACTIONS_REMINDER = """⚠️ Security Warning: You are editing a GitHub Actions workflow file. Be aware of these security risks:

1. **Command Injection**: Never use untrusted input (like issue titles, PR descriptions, commit messages) directly in run: commands without proper escaping
2. **Use environment variables**: Instead of ${'$'}{{ github.event.issue.title }}, use env: with proper quoting
3. **Review the guide**: https://github.blog/security/vulnerability-research/how-to-catch-github-actions-workflow-injections-before-attackers-do/

Example of UNSAFE pattern to avoid:
run: echo "${'$'}{{ github.event.issue.title }}"

Example of SAFE pattern:
env:
  TITLE: ${'$'}{{ github.event.issue.title }}
run: echo "${'$'}TITLE"

Other risky inputs to be careful with:
- github.event.issue.body
- github.event.pull_request.title
- github.event.pull_request.body
- github.event.comment.body
- github.event.review.body
- github.event.review_comment.body
- github.event.pages.*.page_name
- github.event.commits.*.message
- github.event.head_commit.message
- github.event.head_commit.author.email
- github.event.head_commit.author.name
- github.event.commits.*.author.email
- github.event.commits.*.author.name
- github.event.pull_request.head.ref
- github.event.pull_request.head.label
- github.event.pull_request.head.repo.default_branch
- github.event.client_payload.* (repository_dispatch events — attacker can set any field)

4. **Ref injection**: Never use untrusted input in `ref:` parameters of `actions/checkout`. For `client_payload.pr_number`, validate it matches `^[0-9]+${'$'}` before using in `ref: refs/pull/${'$'}{{ ... }}/head`
- github.head_ref"""

private val CHILD_PROCESS_EXEC_REMINDER = """⚠️ Security Warning: Using child_process.exec() can lead to command injection vulnerabilities.

exec() runs the command string through a shell, so any user input interpolated into it can inject arbitrary commands. Prefer child_process.execFile() (or spawn()) with an argument array instead of building a shell string.

Instead of:
  exec(`command ${'$'}{userInput}`)

Use:
  import { execFile } from 'node:child_process'
  execFile('command', [userInput], callback)

Why execFile/spawn with an argument array is safer:
- No shell is involved, so shell metacharacters in arguments are not interpreted
- Arguments are passed directly to the program rather than interpolated into a command string

Only use exec() if you absolutely need shell features and the input is guaranteed to be safe."""

private const val SUBPROCESS_SHELL_REMINDER = """⚠️ Security Warning: Using subprocess with shell=True enables command injection.

UNSAFE:
  subprocess.run(f"ls {user_input}", shell=True)
  subprocess.call("grep " + pattern, shell=True)

SAFE - pass arguments as a list without shell:
  subprocess.run(["ls", user_input])
  subprocess.call(["grep", pattern])

When arguments are passed as a list without shell=True, special characters cannot be interpreted as shell metacharacters."""

private const val GO_EXEC_SHELL_REMINDER = """⚠️ Security Warning: Using exec.Command with a shell interpreter (sh/bash) enables command injection.

UNSAFE:
  exec.Command("sh", "-c", "ping -c 1 " + host)
  exec.Command("bash", "-c", fmt.Sprintf("df -h %s", path))

SAFE - pass arguments directly without a shell:
  exec.Command("ping", "-c", "1", host)
  exec.Command("df", "-h", path)

When arguments are passed directly (not through a shell), special characters in user input cannot be interpreted as shell metacharacters. This prevents command injection entirely.

Additionally, validate user inputs:
- For hostnames/IPs: use net.ParseIP() or a hostname regex
- For file paths: use filepath.Clean() and verify the result is within an allowed directory
- For numeric values: parse to int/float first"""

/** Asal `SECURITY_PATTERNS` — 25 rules, asal order me. */
val SECURITY_GUIDANCE_PATTERNS: List<SecurityGuidanceRule> by lazy {
    listOf(
    SecurityGuidanceRule(
        "github_actions_workflow", GITHUB_ACTIONS_REMINDER,
        pathCheck = { path -> ".github/workflows/" in path && (path.endsWith(".yml") || path.endsWith(".yaml")) }
    ),
    SecurityGuidanceRule(
        "child_process_exec", CHILD_PROCESS_EXEC_REMINDER,
        substrings = listOf("child_process.exec", "execSync("),
        regex = sgRegex("""(?<![a-zA-Z0-9_\.])exec\("""),
        pathFilter = JS_ONLY
    ),
    SecurityGuidanceRule(
        "new_function_injection",
        "⚠️ Security Warning: Using new Function() with string interpolation is a CODE INJECTION vulnerability. If any variable is concatenated or interpolated into the function body string, an attacker controlling that variable can execute arbitrary code. Use safe alternatives: for property access use obj[key] or array.reduce((o, k) => o[k], root); for computation use a safe expression parser. NEVER interpolate untrusted strings into new Function() bodies.",
        substrings = listOf("new Function")
    ),
    SecurityGuidanceRule(
        "eval_injection",
        "⚠️ Security Warning: eval() executes arbitrary code and is a major security risk. Use JSON.parse() for data, ast.literal_eval() for Python literals, or a safe expression parser. If this is safe or is explicitly needed, briefly document that in a comment before continuing.",
        regex = sgRegex("""(?<![a-zA-Z0-9_\.])eval\("""),
        pathFilter = NOT_DOCS
    ),
    SecurityGuidanceRule(
        "react_dangerously_set_html",
        "⚠️ Security Warning: dangerouslySetInnerHTML can lead to XSS vulnerabilities if used with untrusted content. Ensure all content is properly sanitized using an HTML sanitizer library like DOMPurify, or use safe alternatives.",
        substrings = listOf("dangerouslySetInnerHTML")
    ),
    SecurityGuidanceRule(
        "document_write_xss",
        "⚠️ Security Warning: document.write() can be exploited for XSS attacks and has performance issues. Use DOM manipulation methods like createElement() and appendChild() instead.",
        substrings = listOf("document.write")
    ),
    SecurityGuidanceRule(
        "innerHTML_xss",
        "⚠️ Security Warning: Setting innerHTML with untrusted content can lead to XSS vulnerabilities. Use textContent for plain text or safe DOM methods for HTML content. If you need HTML support, consider using an HTML sanitizer library such as DOMPurify.",
        substrings = listOf(".innerHTML =", ".innerHTML=")
    ),
    SecurityGuidanceRule(
        "pickle_deserialization", UNSAFE_DESERIALIZATION_REMINDER,
        regex = sgRegex("""(?<![a-zA-Z0-9_])pickle\.(loads?|Unpickler)\b|(?<![a-zA-Z0-9_])pkl_load\("""),
        pathFilter = PY_ONLY
    ),
    SecurityGuidanceRule(
        "os_system_injection",
        "⚠️ Security Warning: os.system() runs a shell and is a command-injection sink. Use subprocess.run([...]) with a list of arguments instead. If this is safe or is explicitly needed, briefly document that in a comment before continuing.",
        substrings = listOf("from os import system"),
        regex = sgRegex("""\bos\.system\s*\("""),
        pathFilter = PY_ONLY
    ),
    SecurityGuidanceRule(
        "python_subprocess_shell", SUBPROCESS_SHELL_REMINDER,
        regex = sgRegex("""subprocess\.(?:run|call|Popen|check_output|check_call)\(.*shell\s*=\s*True""")
    ),
    SecurityGuidanceRule(
        "go_exec_shell_injection", GO_EXEC_SHELL_REMINDER,
        regex = sgRegex("""exec\.Command\(\s*"(?:sh|bash|/bin/sh|/bin/bash)"""")
    ),
    SecurityGuidanceRule(
        "unsafe_yaml_load", UNSAFE_YAML_LOAD_REMINDER,
        regex = sgRegex("""\byaml\.load\s*\((?![^)\n]{0,80}\bSafe)""")
    ),
    SecurityGuidanceRule(
        "node_createcipher_no_iv",
        "⚠️ Security Warning: Use crypto.createCipheriv() / createDecipheriv(). createCipher was removed in Node 22 and derives the key insecurely (no IV, MD5-based KDF).",
        regex = sgRegex("""\bcrypto\.(createCipher|createDecipher)\b""")
    ),
    SecurityGuidanceRule(
        "aes_ecb_mode",
        "⚠️ Security Warning: Use AES-GCM or AES-CBC with HMAC. ECB mode leaks plaintext structure (identical blocks encrypt to identical ciphertext).",
        regex = sgRegex("""\bAES\.MODE_ECB\b|\bmodes\.ECB\s*\(|[\x22\x27]aes-\d+-ecb[\x22\x27]""")
    ),
    SecurityGuidanceRule(
        "tls_verification_disabled",
        "⚠️ Security Warning: Don't disable TLS verification. This allows MITM attacks. For self-signed dev certs, add the CA to your trust store or use a properly-issued cert.",
        regex = sgRegex("""\bverify\s*=\s*False\b|rejectUnauthorized\s*:\s*false|InsecureSkipVerify\s*:\s*true|NODE_TLS_REJECT_UNAUTHORIZED\s*=[\x22\x27]?0|ssl\._create_unverified_context|check_hostname\s*=\s*False""")
    ),
    SecurityGuidanceRule(
        "marshal_loads", UNSAFE_DESERIALIZATION_REMINDER,
        regex = sgRegex("""\bmarshal\.loads?\s*\(""")
    ),
    SecurityGuidanceRule(
        "shelve_open", UNSAFE_DESERIALIZATION_REMINDER,
        regex = sgRegex("""\bshelve\.open\s*\(""")
    ),
    SecurityGuidanceRule(
        "xml_unsafe_parse",
        "⚠️ Security Warning: Use defusedxml.ElementTree. Python's stdlib XML parsers are vulnerable to XXE (external entity) and billion-laughs attacks by default.",
        regex = sgRegex("""\b(xml\.etree\.ElementTree|ElementTree|ET)\.(parse|fromstring|XML)\s*\(|\bminidom\.(parse|parseString)\s*\(|\bxml\.sax\.(parse|make_parser)\b""")
    ),
    SecurityGuidanceRule(
        "pickle_variants_load", UNSAFE_DESERIALIZATION_REMINDER,
        regex = sgRegex("""\b(cPickle|cloudpickle|dill)\.(load|loads)\s*\(""")
    ),
    SecurityGuidanceRule(
        "outerHTML_xss",
        "⚠️ Security Warning: Use textContent or sanitize with DOMPurify. outerHTML assignment is an XSS sink equivalent to innerHTML.",
        substrings = listOf(".outerHTML =", ".outerHTML=")
    ),
    SecurityGuidanceRule(
        "insertAdjacentHTML_xss",
        "⚠️ Security Warning: Use insertAdjacentText() or sanitize with DOMPurify. insertAdjacentHTML is an XSS sink.",
        substrings = listOf(".insertAdjacentHTML(")
    ),
    SecurityGuidanceRule(
        "script_src_without_sri",
        "⚠️ Security Warning: Add integrity=\"sha384-...\" crossorigin=\"anonymous\" to external script tags. Loading scripts without Subresource Integrity exposes you to CDN compromise.",
        regex = sgRegex("""<script\s+(?![^>]{0,400}integrity\s*=)[^>]{0,200}src\s*=\s*[\x22\x27](?:https?:)?//[^\x22\x27]{1,300}[\x22\x27][^>]{0,100}>""")
    ),
    SecurityGuidanceRule(
        "torch_unsafe_load", UNSAFE_TORCH_LOAD_REMINDER,
        regex = sgRegex("""(?:\btorch\.load|\.torch_load)\s*\((?![^)\n]{0,200}weights_only\s*=\s*True)""")
    ),
    SecurityGuidanceRule(
        "yaml_unsafe_load_variants", UNSAFE_YAML_LOAD_REMINDER,
        regex = sgRegex("""(?:\byaml\.unsafe_load|\.yaml_unsafe_load)\s*\(""")
    ),
    SecurityGuidanceRule(
        "pickle_wrapper_load", UNSAFE_DESERIALIZATION_REMINDER,
        regex = sgRegex("""\bjoblib\.load\s*\(|\b(?:pd|pandas)\.read_pickle\s*\(|\.cloudpickle_load\s*\(|\b(?:np|numpy)\.load\s*\([^)\n]{0,200}allow_pickle\s*=\s*True""")
    )
    )
}

/** Asal `_MAX_SCAN_BYTES` — isse bada content scan nahi hota. */
const val SECURITY_GUIDANCE_MAX_SCAN_BYTES: Int = 256 * 1024

/**
 * Plugin engine — asal `__init__.py` ke hooks ka Kotlin roop.
 * `config` ke env flags constructor se aate hain (test ke liye override).
 */
class SecurityGuidance(val config: SecurityGuidanceConfig = SecurityGuidanceConfig.fromEnv()) {
    companion object {
        /** App-wide instance — HermesApp set karta hai (CheckpointManager.shared jaisa). */
        @Volatile
        var shared: SecurityGuidance? = null

        /** Asal `_TARGET_TOOLS` — tool name -> (path arg, content args). */
        val TARGET_TOOLS: Map<String, Pair<String, List<String>>> = mapOf(
            "write_file" to ("path" to listOf("content")),
            "patch" to ("path" to listOf("new_string", "patch")),
            "skill_manage" to ("file_path" to listOf("file_content", "new_string"))
        )
    }

    /** Asal `_rule_matches` — ek rule, ek write par. */
    fun ruleMatches(rule: SecurityGuidanceRule, path: String, content: String): Boolean {
        try {
            if (rule.pathCheck != null) return rule.pathCheck.invoke(path)
            if (rule.pathFilter != null && !rule.pathFilter.invoke(path)) return false
        } catch (e: Exception) {
            return false
        }
        return rule.substrings.any { it in content } ||
            (rule.regex != null && rule.regex.matcher(content).find())
    }

    /** Asal `_scan_content` — [(ruleName, reminder), ...]; har rule ek call me ek baar. */
    fun scanContent(path: String?, content: String?): List<SecurityFinding> {
        if (content.isNullOrEmpty()) return emptyList()
        if (content.toByteArray(Charsets.UTF_8).size > SECURITY_GUIDANCE_MAX_SCAN_BYTES) return emptyList()
        val safePath = path ?: ""
        return SECURITY_GUIDANCE_PATTERNS
            .filter { ruleMatches(it, safePath, content) }
            .map { SecurityFinding(it.ruleName, it.reminder) }
    }

    /**
     * Asal `_scan_args` — dono hooks ka sajha scan. `args` tool ke
     * parsed args (JsonObject) hain.
     */
    fun scanArgs(toolName: String, args: JsonObject): List<SecurityFinding> {
        val spec = TARGET_TOOLS[toolName] ?: return emptyList()
        if (config.disabled) return emptyList()
        val (pathKey, contentKeys) = spec
        val path = args[pathKey]?.let {
            try {
                val prim = it.jsonPrimitive
                if (prim.isString) prim.content else ""
            } catch (e: Exception) {
                ""
            }
        } ?: ""
        val findings = mutableListOf<SecurityFinding>()
        for (contentKey in contentKeys) {
            val value = try {
                val prim = args[contentKey]?.jsonPrimitive
                if (prim?.isString == true) prim.content else null
            } catch (e: Exception) {
                null
            }
            if (!value.isNullOrEmpty()) findings += scanContent(path, value)
        }
        return findings
    }

    /** Asal `_format_warning_block` — findings se Markdown block. */
    fun formatWarningBlock(findings: List<SecurityFinding>): String {
        val names = findings.joinToString(", ") { it.ruleName }
        val lines = mutableListOf(
            "", "---",
            "⚠️ Security guidance — ${findings.size} pattern${if (findings.size != 1) "s" else ""} matched ($names)",
            ""
        )
        for (finding in findings) {
            lines += finding.reminder
            lines += ""
        }
        lines += "Pattern matches can be false positives. If the construct is safe in this " +
            "context, briefly document why in a code comment and continue. Otherwise, " +
            "fix the code before moving on."
        return lines.joinToString("\n")
    }

    /**
     * Asal `_on_pre_tool_call` — block mode me refuse ka sandesh,
     * warna null (likhne do).
     */
    fun preToolCall(toolName: String, args: JsonObject): String? {
        val findings = if (config.block) scanArgs(toolName, args) else emptyList()
        if (findings.isEmpty()) return null
        return "security-guidance refused this write: " + formatWarningBlock(findings) +
            "\n\nTo override, unset SECURITY_GUIDANCE_BLOCK and retry."
    }

    /**
     * Asal `_on_transform_tool_result` — warn mode me result string
     * ke aakhir me warning block; error results / block mode / non-string
     * par null (badlav nahi).
     */
    fun transformToolResult(toolName: String, args: JsonObject, result: String): String? {
        val findings = if (config.block) emptyList() else scanArgs(toolName, args)
        if (findings.isEmpty()) return null
        try {
            val parsed = Json.parseToJsonElement(result)
            if (parsed is JsonObject && "error" in parsed && parsed.size <= 2) return null
        } catch (e: Exception) {
            // JSON nahi hai — asal bhi ValueError par aage badhta hai.
        }
        return result + "\n\n" + formatWarningBlock(findings)
    }

    /**
     * Android roop — JSON result ke andar `"security_guidance"` field
     * jodna (asal string-append ki jagah; fileMutationResultLanded
     * strict-parse karta hai, isliye JSON valid rehna chahiye).
     * Findings na hon ya result success-JSON na ho toh result waisa ka waisa.
     */
    fun decorateJsonResult(toolName: String, args: JsonObject, result: String): String {
        if (config.block) return result
        val findings = scanArgs(toolName, args)
        if (findings.isEmpty()) return result
        val parsed = try {
            Json.parseToJsonElement(result)
        } catch (e: Exception) {
            return result
        }
        if (parsed !is JsonObject) return result
        if ("error" in parsed) return result
        val success = try {
            parsed["success"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
        } catch (e: Exception) {
            null
        }
        if (success != true) return result
        val decorated = buildJsonObject {
            for ((key, value) in parsed) put(key, value)
            put("security_guidance", formatWarningBlock(findings))
        }
        return Json.encodeToString(JsonObject.serializer(), decorated)
    }
}
