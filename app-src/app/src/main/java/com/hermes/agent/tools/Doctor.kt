package com.hermes.agent.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * `hermes doctor` ka Android roop — PARITY_LIST §15: "Doctor / diagnostics".
 *
 * Asal roop: `hermes_cli/doctor.py` + `doctor_report.py` + `doctor_live.py` +
 * `doctor_config.py` / `doctor_platform.py` / `doctor_state.py` / `doctor_tools.py`.
 *
 * Asal niyam (yaha bhi):
 * - `run_doctor` `DOCTOR_CHECKS` ko order se chalata hai; har check apni rows
 *   print karta hai aur ek `Finding` lautata hai (auto-fixable `issues`,
 *   manual-only `manual_issues`, lagaye gaye fix `fixed`).
 * - Aakhri summary `_print_summary` jaisa: fix mode me "Fixed N issue(s).",
 *   warna "Found N issue(s) to address:" + numbered list, ya "All checks passed!".
 * - Exit code = 1 jab koi issue bache, warna 0.
 * - Live probes (`--live`) sirf opt-in hain: saste metadata GET, kabhi
 *   generation call nahi; `classify_http` 2xx ko pass, 401/403 ko key-hint
 *   ke saath fail karta hai.
 * - Doctor kabhi token refresh nahi karta (auth rows sirf snapshot hain) aur
 *   kabhi key/secret ki value print nahi karta (sirf "set hai / nahi" ginati).
 *
 * Android badlav:
 * - Python/terminal/desktop wale checks (Python env, node/npm, git/rg, s6
 *   supervision, certificates store, web dashboard import) phone par koi
 *   matlab nahi rakhte — woh `SKIP` row bankar report me darj hote hain
 *   ("desktop-only"), chhupaye nahi jate.
 * - HERMES_HOME ki jagah app ka `filesDir` hai; `~/.hermes/.env` ki jagah
 *   app ke andar ki config hai; gateway service ki jagah Android foreground
 *   service ki haalat hai.
 * - Saare live probes `DoctorEnv.httpGet` se hote hain (test me fake-able);
 *   koi check seedha network nahi chhoota.
 * - Check bodies `DoctorEnv` probe interface par hain — Android impl
 *   `HermesApp` wiring ke saath aayega (ek call: `Doctor.run(env, ...)`).
 */
object Doctor {

    // ── doctor_report.py: Finding ──────────────────────────────────────────

    /** Ek check ka yogdaan — asal `Finding` dataclass jaisa. */
    class Finding {
        val issues: MutableList<String> = mutableListOf()
        val manualIssues: MutableList<String> = mutableListOf()
        var fixed: Int = 0

        fun merge(other: Finding) {
            issues.addAll(other.issues)
            manualIssues.addAll(other.manualIssues)
            fixed += other.fixed
        }

        /** `issues + manual_issues` — summary isi par banta hai. */
        fun remaining(): List<String> = issues + manualIssues

        fun isClean(): Boolean = issues.isEmpty() && manualIssues.isEmpty()
    }

    // ── doctor_report.py: rows ────────────────────────────────────────────

    enum class Severity { OK, WARN, FAIL, INFO, SKIP }

    data class Row(val severity: Severity, val text: String, val detail: String = "")

    /** Ek section ki rows + uska Finding. */
    data class SectionResult(val title: String?, val rows: List<Row>, val finding: Finding)

    /** Poori doctor run ka natija — text + JSON dono render hote hain. */
    data class Report(val sections: List<SectionResult>, val shouldFix: Boolean) {
        fun totalFinding(): Finding {
            val total = Finding()
            sections.forEach { total.merge(it.finding) }
            return total
        }

        /** Asal `_print_summary` ka text (rang hata kar — rang UI layer ka hai). */
        fun renderSummary(): String {
            val total = totalFinding()
            val remaining = total.remaining()
            val out = StringBuilder()
            out.append("\n")
            if (shouldFix && total.fixed > 0) {
                out.append("─".repeat(60)).append("\n")
                out.append("  Fixed ${total.fixed} issue(s).")
                if (remaining.isNotEmpty()) {
                    out.append(" ${remaining.size} issue(s) require manual intervention.")
                }
                out.append("\n\n")
                if (remaining.isNotEmpty()) {
                    remaining.forEachIndexed { i, issue -> out.append("  ${i + 1}. $issue\n") }
                    out.append("\n")
                }
            } else if (remaining.isNotEmpty()) {
                out.append("─".repeat(60)).append("\n")
                out.append("  Found ${remaining.size} issue(s) to address:\n\n")
                remaining.forEachIndexed { i, issue -> out.append("  ${i + 1}. $issue\n") }
                out.append("\n")
                if (!shouldFix) {
                    out.append("  Tip: run 'hermes doctor --fix' to auto-fix what's possible.\n")
                }
            } else {
                out.append("─".repeat(60)).append("\n")
                out.append("  All checks passed! 🎉\n")
            }
            out.append("\n")
            return out.toString()
        }

        fun toJson(): JsonObject = buildJsonObject {
            put("fixed", totalFinding().fixed)
            put("issues", buildJsonArray { totalFinding().issues.forEach { add(JsonPrimitive(it)) } })
            put("manual_issues", buildJsonArray { totalFinding().manualIssues.forEach { add(JsonPrimitive(it)) } })
            put("sections", buildJsonArray {
                sections.forEach { s ->
                    add(buildJsonObject {
                        s.title?.let { put("title", it) }
                        put("rows", buildJsonArray {
                            s.rows.forEach { r ->
                                add(buildJsonObject {
                                    put("severity", r.severity.name.lowercase(Locale.US))
                                    put("text", r.text)
                                    if (r.detail.isNotEmpty()) put("detail", r.detail)
                                })
                            }
                        })
                    })
                }
            })
        }
    }

    /** `check_bool` jaisa row-builder — cond sach ho toh ok-row, warna warn (fail=true par fail-row); cond lautata hai. */
    fun checkBool(
        rows: MutableList<Row>,
        cond: Boolean,
        ok: Pair<String, String>,
        bad: Pair<String, String>,
        fail: Boolean = false,
    ): Boolean {
        val (text, detail) = if (cond) ok else bad
        rows.add(Row(if (cond) Severity.OK else if (fail) Severity.FAIL else Severity.WARN, text, detail))
        return cond
    }

    /** `ensure_dir` — dir ho toh ok; --fix par banao (fixed++); warna warn "(will be created on first use)". */
    fun ensureDir(
        finding: Finding,
        rows: MutableList<Row>,
        shouldFix: Boolean,
        exists: Boolean,
        create: () -> Boolean,
        existsMsg: String,
        createdMsg: String,
        missingMsg: String,
    ) {
        if (exists) {
            rows.add(Row(Severity.OK, existsMsg))
        } else if (shouldFix) {
            if (create()) {
                rows.add(Row(Severity.OK, createdMsg))
                finding.fixed += 1
            } else {
                rows.add(Row(Severity.WARN, missingMsg, "(could not create)"))
            }
        } else {
            rows.add(Row(Severity.WARN, missingMsg, "(will be created on first use)"))
        }
    }

    /** `warn_on_error` — best-effort block: exception par warn row (`{e}` = sandesh), fail nahi hota. */
    fun <T> warnOnError(
        rows: MutableList<Row>,
        text: String,
        detail: String = "({e})",
        block: () -> T,
    ): T? {
        return try {
            block()
        } catch (e: Exception) {
            if (text.isNotEmpty()) {
                val msg = e.message?.takeIf { it.isNotEmpty() } ?: e.javaClass.simpleName
                rows.add(
                    Row(
                        Severity.WARN,
                        text.replace("{e}", msg),
                        detail.replace("{e}", msg),
                    ),
                )
            }
            null
        }
    }

    // ── doctor.py: _PROVIDER_ENV_HINTS (akshar-ba-akshar) ──────────────────

    val providerEnvHints: List<String> = listOf(
        "DEEPINFRA_API_KEY", "OPENROUTER_API_KEY", "OPENAI_API_KEY", "ANTHROPIC_API_KEY", "ANTHROPIC_TOKEN",
        "OPENAI_BASE_URL", "NOUS_API_KEY", "GLM_API_KEY", "ZAI_API_KEY", "Z_AI_API_KEY", "KIMI_API_KEY",
        "KIMI_CN_API_KEY", "GMI_API_KEY", "FIREWORKS_API_KEY", "ACTUAL_API_KEY", "ACTUAL_BASE_URL", "MINIMAX_API_KEY",
        "MINIMAX_CN_API_KEY", "KILOCODE_API_KEY", "DEEPSEEK_API_KEY", "DASHSCOPE_API_KEY", "HF_TOKEN",
        "AI_GATEWAY_API_KEY", "OPENCODE_ZEN_API_KEY", "OPENCODE_GO_API_KEY", "COMMANDCODE_API_KEY", "XIAOMI_API_KEY",
        "TOKENHUB_API_KEY", "TOKENPLAN_API_KEY",
    )

    // ── doctor_live.py: probe tables (akshar-ba-akshar) ────────────────────

    /** Metadata-only endpoints — koi generation credit nahi kharch hota. */
    val keyedProbes: Map<String, Triple<String, String, String>> = mapOf(
        "Firecrawl" to Triple("https://api.firecrawl.dev/v2/team/credit-usage", "FIRECRAWL_API_KEY", "Bearer"),
        "FAL" to Triple("https://fal.ai/api/models?page=1", "FAL_KEY", "Key"),
    )

    /** Network kabhi nahi chhoone wale TTS/STT providers. */
    val localAudioProviders: Set<String> = setOf("", "local", "edge", "neutts", "kittentts", "piper")

    val audioProbes: Map<String, Triple<String, String, String>> = mapOf(
        "openai" to Triple("https://api.openai.com/v1/models", "OPENAI_API_KEY", "Bearer"),
        "groq" to Triple("https://api.groq.com/openai/v1/models", "GROQ_API_KEY", "Bearer"),
        "elevenlabs" to Triple("https://api.elevenlabs.io/v1/voices", "ELEVENLABS_API_KEY", "xi"),
    )

    const val DEFAULT_PROBE_TIMEOUT_SECONDS: Double = 10.0

    // ── doctor_live.py: ProbeResult + _classify_http ───────────────────────

    enum class ProbeStatus { PASS, WARN, FAIL, SKIP }

    data class ProbeResult(val name: String, val status: ProbeStatus, val detail: String = "")

    /**
     * `_classify_http` — 2xx pass; 401/403 par key-hint ke saath fail;
     * baaki code par sirf code. `code = null` par Python "(HTTP None)" deta hai.
     */
    fun classifyHttp(name: String, code: Int?, keyHint: String): ProbeResult {
        if (code != null && code in 200..299) {
            return ProbeResult(name, ProbeStatus.PASS, "(HTTP $code)")
        }
        val codeText = code?.toString() ?: "None"
        return if (code == 401 || code == 403) {
            ProbeResult(name, ProbeStatus.FAIL, "(HTTP $codeText — check $keyHint)")
        } else {
            ProbeResult(name, ProbeStatus.FAIL, "(HTTP $codeText)")
        }
    }

    /** `_keyed_probe` — key nahi toh skip; warna metadata GET + classify. */
    fun keyedProbe(
        name: String,
        url: String,
        envVar: String,
        scheme: String,
        env: DoctorEnv,
    ): ProbeResult {
        val key = (env.envVar(envVar) ?: "").trim()
        if (key.isEmpty()) return ProbeResult(name, ProbeStatus.SKIP, "(not configured)")
        val code = env.httpGet(url, mapOf("Authorization" to "$scheme $key"))
        return classifyHttp(name, code, envVar)
    }

    /** `_probe_audio` — local provider skip; anjaan provider skip; key nahi toh warn; warna classify. */
    fun audioProbe(kind: String, configProvider: String?, env: DoctorEnv): ProbeResult {
        val name = kind.uppercase(Locale.US)
        val provider = (configProvider ?: "").trim().lowercase(Locale.US)
        if (provider in localAudioProviders) {
            return ProbeResult(
                name,
                ProbeStatus.SKIP,
                "(provider '${provider.ifEmpty { "local" }}' — no remote backend to probe)",
            )
        }
        val probe = audioProbes[provider]
            ?: return ProbeResult(name, ProbeStatus.SKIP, "(provider '$provider' — no live probe implemented)")
        val (url, envVar, scheme) = probe
        val key = (env.envVar(envVar) ?: "").trim()
        if (key.isEmpty()) {
            return ProbeResult(name, ProbeStatus.WARN, "(provider '$provider' configured but $envVar is not set)")
        }
        val headers = if (scheme == "xi") mapOf("xi-api-key" to key) else mapOf("Authorization" to "Bearer $key")
        val result = classifyHttp(name, env.httpGet(url, headers), envVar)
        return result.copy(detail = "($provider) ${result.detail}")
    }

    /** `_report` — probe natije ko row banao; fail par issue jodo. */
    fun reportProbe(result: ProbeResult, rows: MutableList<Row>, finding: Finding) {
        when (result.status) {
            ProbeStatus.PASS -> rows.add(Row(Severity.OK, result.name, result.detail))
            ProbeStatus.WARN -> rows.add(Row(Severity.WARN, result.name, result.detail))
            ProbeStatus.FAIL -> {
                rows.add(Row(Severity.FAIL, result.name, result.detail))
                finding.issues.add("Live probe failed: ${result.name} ${result.detail}")
            }
            ProbeStatus.SKIP -> rows.add(Row(Severity.INFO, "${result.name} ${result.detail} — skipped"))
        }
    }

    /** `_run_one` — ek probe catch-all ke saath; crash kabhi doctor nahi rokta. */
    fun runOneProbe(name: String, rows: MutableList<Row>, finding: Finding, fn: () -> ProbeResult): ProbeResult {
        val result = try {
            fn()
        } catch (e: java.util.concurrent.TimeoutException) {
            ProbeResult(name, ProbeStatus.FAIL, "(timed out: ${e.message ?: "timeout"})")
        } catch (e: Exception) {
            val msg = e.message?.takeIf { it.isNotEmpty() } ?: e.javaClass.simpleName
            if ("time" in msg.lowercase(Locale.US)) {
                ProbeResult(name, ProbeStatus.FAIL, "(timed out: $msg)")
            } else {
                ProbeResult(name, ProbeStatus.FAIL, "($msg)")
            }
        }
        reportProbe(result, rows, finding)
        return result
    }

    /** `_login_row` — OAuth status dict ki ok/warn row; show_error par error hint neeche. */
    fun loginRow(
        rows: MutableList<Row>,
        label: String,
        loggedIn: Boolean,
        error: String?,
        okDetail: String = "(logged in)",
        showError: Boolean = false,
    ): Boolean {
        val ok = checkBool(rows, loggedIn, label to okDetail, label to "(not logged in)")
        if (!ok && showError && !error.isNullOrEmpty()) {
            rows.add(Row(Severity.INFO, error))
        }
        return ok
    }

    // ── sizefmt.format_bytes (akshar-ba-akshar) ────────────────────────────

    /** `1234567 -> '1.2 MB'`; None/na-parse par "?". */
    fun formatBytes(n: Number?): String {
        val size0 = n?.toDouble() ?: return "?"
        if (size0.isNaN()) return "?"
        if (size0 < 1024) return "${size0.toInt()} B"
        var size = size0
        for (unit in listOf("KB", "MB", "GB")) {
            size /= 1024.0
            if (size < 1024) return "${"%.1f".format(Locale.US, size)} $unit"
        }
        return "${"%.1f".format(Locale.US, size / 1024.0)} TB"
    }

    // ── doctor_state.py: unpruned_cache_hogs ──────────────────────────────

    /** Cache-root entries (pruned dirs `scratch`/`terminal` ko chhod kar) jo 1 GiB se badi hain — bade se chhote kram me. */
    fun unprunedCacheHogs(
        entries: List<Pair<String, Long>>,
        minBytes: Long = 1L shl 30,
    ): List<Pair<String, Long>> {
        val pruned = setOf("scratch", "terminal")
        return entries
            .filter { (name, size) -> name !in pruned && size >= minBytes }
            .sortedByDescending { it.second }
    }

    // ── Probe interface (Android impl HermesApp wiring se aayega) ──────────

    /** OAuth status snapshot — doctor kabhi token refresh nahi karta. */
    data class OAuthStatus(val loggedIn: Boolean, val error: String? = null, val region: String? = null)

    interface DoctorEnv {
        /** App ke filesDir ke andar rel path (jaise "sessions", "SOUL.md"). */
        fun dirExists(rel: String): Boolean
        fun createDir(rel: String): Boolean
        fun fileExists(rel: String): Boolean
        fun readText(rel: String): String?
        fun writeText(rel: String, content: String): Boolean
        fun fileSize(rel: String): Long?
        /** File ke pehle [length] bytes (SQLite header jaanch ke liye); null = padha nahi gaya. */
        fun readHeaderBytes(rel: String, length: Int): ByteArray?
        fun freeBytes(): Long
        fun totalBytes(): Long
        /** Provider env var / stored key ki maujoodgi — VALUE kabhi nahi lautata. */
        fun envVar(name: String): String?
        /** Metadata GET — sirf HTTP status code lautata hai (body nahi). Null = network fail. */
        fun httpGet(url: String, headers: Map<String, String>): Int?
        fun appVersion(): String
        fun installerName(): String
        fun gatewayRunning(): Boolean
        fun webViewAvailable(): Boolean
        fun skillsIndexCount(): Int?
        fun cronJobsCount(): Int?
        fun sessionsCount(): Int?
        fun memoryProviderName(): String?
        fun oauthStatus(provider: String): OAuthStatus
        fun ttsProvider(): String?
        fun sttProvider(): String?
        fun configuredModelProvider(): String?
        fun profiles(): List<String>
        fun cacheDirSizes(): List<Pair<String, Long>>
        fun isZeroedDb(rel: String): Boolean
    }

    // ── DOCTOR_CHECKS order (asal doctor.py jaisa) + Android mapping ───────

    enum class AndroidSupport { SUPPORTED, DESKTOP_ONLY, PARTIAL }

    data class CheckDef(val title: String?, val id: String, val support: AndroidSupport)

    /** Asal `DOCTOR_CHECKS` ka order — title null = check apna header khud print karta hai. */
    val checkDefs: List<CheckDef> = listOf(
        CheckDef("Security Advisories", "security_advisories", AndroidSupport.SUPPORTED),
        CheckDef("MCP Server Security", "mcp_security", AndroidSupport.DESKTOP_ONLY),
        CheckDef("Python Environment", "python_environment", AndroidSupport.DESKTOP_ONLY),
        CheckDef("SSL / CA Certificates", "certificates", AndroidSupport.DESKTOP_ONLY),
        CheckDef("Required Packages", "required_packages", AndroidSupport.DESKTOP_ONLY),
        CheckDef(null, "web_dashboard_import", AndroidSupport.DESKTOP_ONLY),
        CheckDef("Configuration Files", "env_file", AndroidSupport.SUPPORTED),
        CheckDef(null, "config_file", AndroidSupport.SUPPORTED),
        CheckDef(null, "config_drift", AndroidSupport.PARTIAL),
        CheckDef("xAI Model Retirement (May 15, 2026)", "xai_retirement", AndroidSupport.SUPPORTED),
        CheckDef("Session Reset (timers removed Sep 7, 2026)", "retired_session_reset", AndroidSupport.PARTIAL),
        CheckDef("Auth Providers", "auth_providers", AndroidSupport.SUPPORTED),
        CheckDef("Directory Structure", "directory_structure", AndroidSupport.SUPPORTED),
        CheckDef(null, "state_db", AndroidSupport.SUPPORTED),
        CheckDef(null, "cron_store", AndroidSupport.SUPPORTED),
        CheckDef(null, "checkpoint_store", AndroidSupport.SUPPORTED),
        CheckDef(null, "gateway_supervision", AndroidSupport.SUPPORTED),
        CheckDef(null, "command_installation", AndroidSupport.SUPPORTED),
        CheckDef("External Tools", "git_and_rg", AndroidSupport.DESKTOP_ONLY),
        CheckDef(null, "terminal_backend", AndroidSupport.DESKTOP_ONLY),
        CheckDef(null, "node_and_browser", AndroidSupport.PARTIAL),
        CheckDef(null, "npm_audit", AndroidSupport.DESKTOP_ONLY),
        CheckDef("API Connectivity", "api_connectivity", AndroidSupport.SUPPORTED),
        CheckDef("Tool Availability", "tool_availability", AndroidSupport.SUPPORTED),
        CheckDef("Skills Hub", "skills_hub", AndroidSupport.SUPPORTED),
        CheckDef("Memory Provider", "memory_provider", AndroidSupport.SUPPORTED),
        CheckDef("NeMo Relay Plugins", "relay_plugins", AndroidSupport.DESKTOP_ONLY),
        CheckDef(null, "profiles", AndroidSupport.SUPPORTED),
    )

    // ── Android check bodies ───────────────────────────────────────────────

    private fun skipRow(rows: MutableList<Row>, id: String) {
        rows.add(Row(Severity.SKIP, id, "(desktop-only — not applicable on Android)"))
    }

    private fun checkSecurityAdvisories(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        // App me abhi koi advisory list nahi hai — jab aayegi, ack store se judengi.
        rows.add(Row(Severity.OK, "No known security advisories"))
    }

    private fun checkEnvFile(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        val setCount = providerEnvHints.count { !(env.envVar(it) ?: "").isBlank() }
        checkBool(
            rows,
            env.fileExists(".env") || setCount > 0,
            ".env / provider credentials present" to "($setCount of ${providerEnvHints.size} provider hints set)",
            "No provider credentials configured" to "(set a provider key in Settings)",
        )
    }

    private fun checkConfigFile(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        checkBool(
            rows,
            env.fileExists("config.yaml"),
            "config.yaml exists" to "",
            "config.yaml not found" to "(defaults will be used)",
        )
    }

    private fun checkConfigDrift(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        // Asal protected paths: model.provider/default/base_url/api_key + moa.
        // Android par: model provider set hona chahiye; baaki config se padhe jate hain.
        val provider = env.configuredModelProvider()
        if (provider.isNullOrBlank()) {
            rows.add(Row(Severity.WARN, "model.provider not set", "(no provider configured)"))
        } else {
            rows.add(Row(Severity.OK, "model.provider set", "($provider)"))
        }
    }

    private fun checkXaiRetirement(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        // Retirement date 2026-05-15 — uske baad xAI model configure ho toh warn.
        val provider = env.configuredModelProvider() ?: ""
        val retired = provider.lowercase(Locale.US).contains("xai")
        val now = System.currentTimeMillis()
        val retirementMs = 1778803200000L // 2026-05-15T00:00:00Z
        if (retired && now >= retirementMs) {
            rows.add(Row(Severity.WARN, "xAI model retired (May 15, 2026)", "(switch provider in Settings)"))
            f.manualIssues.add("xAI model retired — switch provider in Settings")
        } else {
            rows.add(Row(Severity.OK, "No retired xAI model configured"))
        }
    }

    private fun checkRetiredSessionReset(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        // Timers Sep 7, 2026 ko hate — purana timer config mile toh warn.
        if (env.fileExists("sessions/timers.json")) {
            rows.add(Row(Severity.WARN, "Legacy session timers file present", "(timers were removed Sep 7, 2026)"))
            f.manualIssues.add("Remove legacy sessions/timers.json (session timers were removed)")
        } else {
            rows.add(Row(Severity.OK, "No legacy session timers"))
        }
    }

    private fun checkAuthProviders(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        warnOnError(rows, "Auth provider status", "(could not check: {e})") {
            loginRow(rows, "Nous Portal auth", env.oauthStatus("nous").loggedIn, env.oauthStatus("nous").error)
            val codex = env.oauthStatus("codex")
            loginRow(rows, "OpenAI Codex auth", codex.loggedIn, codex.error, showError = true)
            val minimax = env.oauthStatus("minimax")
            val minimaxOk = checkBool(
                rows,
                minimax.loggedIn,
                "MiniMax OAuth" to "(logged in, region=${minimax.region ?: "global"})",
                "MiniMax OAuth" to "(not logged in)",
            )
            if (!minimaxOk && minimax.error != null) rows.add(Row(Severity.INFO, minimax.error))
            warnOnError(rows, "") {
                val xai = env.oauthStatus("xai")
                loginRow(rows, "xAI OAuth", xai.loggedIn, xai.error, showError = true)
            }
        }
    }

    private fun checkDirectoryStructure(env: DoctorEnv, shouldFix: Boolean, rows: MutableList<Row>, f: Finding) {
        ensureDir(f, rows, shouldFix, env.dirExists(""), { true }, "App data directory exists", "Created app data directory", "App data directory not found")
        val memoryOn = env.memoryProviderName() != null || env.fileExists("memories/MEMORY.md")
        val subdirs = listOf("cron", "sessions", "logs", "skills") + if (memoryOn) listOf("memories") else emptyList()
        for (sub in subdirs) {
            ensureDir(
                f, rows, shouldFix, env.dirExists(sub), { env.createDir(sub) },
                "filesDir/$sub/ exists", "Created filesDir/$sub/", "filesDir/$sub/ not found",
            )
        }
        // SOUL.md — asal jaisa: content ho toh ok; sirf template ho toh info; na ho toh warn (+ --fix par template).
        val soul = env.readText("SOUL.md")
        if (soul != null) {
            val hasContent = soul.lines().any { it.isNotBlank() && !it.trim().startsWith("<!--") && !it.trim().startsWith("-->") && !it.trim().startsWith("#") }
            if (hasContent) {
                rows.add(Row(Severity.OK, "SOUL.md exists (persona configured)"))
            } else {
                rows.add(Row(Severity.INFO, "SOUL.md exists but is empty — edit it to customize personality"))
            }
        } else {
            rows.add(Row(Severity.WARN, "SOUL.md not found", "(create it to give Hermes a custom personality)"))
            if (shouldFix) {
                val created = env.writeText(
                    "SOUL.md",
                    "# Hermes Agent Persona\n\n<!-- Edit this file to customize how Hermes communicates. -->\n\nYou are Hermes, a helpful AI assistant.\n",
                )
                if (created) {
                    rows.add(Row(Severity.OK, "Created filesDir/SOUL.md with basic template"))
                    f.fixed += 1
                }
            }
        }
        if (memoryOn) {
            for (fname in listOf("MEMORY.md", "USER.md")) {
                val text = env.readText("memories/$fname")
                if (text != null) {
                    rows.add(Row(Severity.OK, "$fname exists (${text.trim().length} chars)"))
                } else {
                    rows.add(Row(Severity.INFO, "$fname not created yet (will be created when the agent first writes a memory)"))
                }
            }
        } else {
            rows.add(Row(Severity.INFO, "Built-in memory files disabled by config"))
        }
    }

    private fun checkStateDb(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        val size = env.fileSize("state.db")
        if (size == null) {
            rows.add(Row(Severity.WARN, "state.db not found", "(will be created on first use)"))
            return
        }
        if (env.isZeroedDb("state.db")) {
            rows.add(Row(Severity.FAIL, "state.db is zeroed (empty/corrupt)", "(restore from a backup)"))
            f.manualIssues.add("state.db is zeroed — restore from a backup")
            return
        }
        val header = env.readHeaderBytes("state.db", 16)
        val magic = "SQLite format 3\u0000".toByteArray(Charsets.UTF_8)
        if (header == null || header.size < 16 || !header.copyOf(16).contentEquals(magic)) {
            rows.add(Row(Severity.WARN, "state.db header unreadable", "(may be corrupt — verify with a backup)"))
            f.manualIssues.add("state.db header unreadable — verify with a backup")
            return
        }
        rows.add(Row(Severity.OK, "state.db present", "(${formatBytes(size)})"))
    }

    private fun checkCronStore(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        val count = env.cronJobsCount()
        if (count == null) {
            rows.add(Row(Severity.WARN, "cron/jobs.json not found", "(will be created on first use)"))
        } else {
            rows.add(Row(Severity.OK, "cron store present", "($count jobs)"))
        }
    }

    private fun checkCheckpointStore(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        checkBool(
            rows, env.dirExists("checkpoints"),
            "checkpoints/ exists" to "", "checkpoints/ not found" to "(will be created on first use)",
        )
    }

    private fun checkGatewaySupervision(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        if (env.gatewayRunning()) {
            rows.add(Row(Severity.OK, "Gateway service running"))
        } else {
            rows.add(Row(Severity.INFO, "Gateway service not running (starts on demand)"))
        }
    }

    private fun checkCommandInstallation(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        rows.add(Row(Severity.OK, "Hermes ${env.appVersion()} installed", "(${env.installerName()})"))
    }

    private fun checkNodeAndBrowser(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        // Node desktop-only hai; browser ki jagah Android WebView hai.
        checkBool(
            rows, env.webViewAvailable(),
            "WebView available" to "(browser tools backend)",
            "WebView not available" to "(browser tools will not work)",
            fail = true,
        )
        rows.add(Row(Severity.SKIP, "node", "(desktop-only — not applicable on Android)"))
    }

    private fun checkApiConnectivity(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        rows.add(Row(Severity.INFO, "Running ${keyedProbes.size} connectivity checks in parallel…"))
        for ((name, probe) in keyedProbes) {
            val (url, envVar, scheme) = probe
            runOneProbe(name, rows, f) { keyedProbe(name, url, envVar, scheme, env) }
        }
        runOneProbe("TTS", rows, f) { audioProbe("tts", env.ttsProvider(), env) }
        runOneProbe("STT", rows, f) { audioProbe("stt", env.sttProvider(), env) }
    }

    private fun checkToolAvailability(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        val free = env.freeBytes()
        val total = env.totalBytes()
        if (total > 0 && free < 100L * 1024 * 1024) {
            rows.add(Row(Severity.FAIL, "Low storage", "(${formatBytes(free)} free of ${formatBytes(total)})"))
            f.manualIssues.add("Free up storage — only ${formatBytes(free)} left")
        } else if (total > 0 && free < 1024L * 1024 * 1024) {
            rows.add(Row(Severity.WARN, "Storage getting low", "(${formatBytes(free)} free of ${formatBytes(total)})"))
        } else {
            rows.add(Row(Severity.OK, "Storage OK", "(${formatBytes(free)} free of ${formatBytes(total)})"))
        }
        val hogs = unprunedCacheHogs(env.cacheDirSizes())
        for ((name, size) in hogs) {
            rows.add(Row(Severity.WARN, "Unpruned cache hog: $name", "(${formatBytes(size)} — no pruner covers it)"))
        }
    }

    private fun checkSkillsHub(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        val count = env.skillsIndexCount()
        if (count == null) {
            rows.add(Row(Severity.WARN, "Skills index not found", "(skills will seed on next launch)"))
        } else {
            rows.add(Row(Severity.OK, "Skills hub ready", "($count skills indexed)"))
        }
    }

    private fun checkMemoryProvider(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        val name = env.memoryProviderName()
        if (name != null) {
            rows.add(Row(Severity.OK, "Memory provider configured", "($name)"))
        } else {
            rows.add(Row(Severity.INFO, "No external memory provider (built-in file store)"))
        }
    }

    private fun checkProfiles(env: DoctorEnv, rows: MutableList<Row>, f: Finding) {
        val profiles = env.profiles()
        if (profiles.isEmpty()) {
            rows.add(Row(Severity.INFO, "No profiles configured (default profile in use)"))
        } else {
            rows.add(Row(Severity.OK, "Profiles present", "(${profiles.size}: ${profiles.joinToString(", ")})"))
        }
    }

    // ── run_doctor ─────────────────────────────────────────────────────────

    data class DoctorResult(val report: Report, val exitCode: Int)

    /**
     * Asal `run_doctor` jaisa: checks order se, findings jodo, summary banao.
     * Exit code 1 jab koi issue bache, warna 0. `live=true` par connectivity
     * probes asal network chhoote hain (opt-in, `--live` jaisa).
     */
    fun run(env: DoctorEnv, shouldFix: Boolean = false, live: Boolean = false): DoctorResult {
        val sections = mutableListOf<SectionResult>()
        for (def in checkDefs) {
            val rows = mutableListOf<Row>()
            val finding = Finding()
            when (def.id) {
                "security_advisories" -> checkSecurityAdvisories(env, rows, finding)
                "mcp_security", "python_environment", "certificates", "required_packages",
                "web_dashboard_import", "git_and_rg", "terminal_backend", "npm_audit",
                "relay_plugins" -> skipRow(rows, def.id)
                "env_file" -> checkEnvFile(env, rows, finding)
                "config_file" -> checkConfigFile(env, rows, finding)
                "config_drift" -> checkConfigDrift(env, rows, finding)
                "xai_retirement" -> checkXaiRetirement(env, rows, finding)
                "retired_session_reset" -> checkRetiredSessionReset(env, rows, finding)
                "auth_providers" -> checkAuthProviders(env, rows, finding)
                "directory_structure" -> checkDirectoryStructure(env, shouldFix, rows, finding)
                "state_db" -> checkStateDb(env, rows, finding)
                "cron_store" -> checkCronStore(env, rows, finding)
                "checkpoint_store" -> checkCheckpointStore(env, rows, finding)
                "gateway_supervision" -> checkGatewaySupervision(env, rows, finding)
                "command_installation" -> checkCommandInstallation(env, rows, finding)
                "node_and_browser" -> checkNodeAndBrowser(env, rows, finding)
                "api_connectivity" -> if (live) checkApiConnectivity(env, rows, finding) else
                    rows.add(Row(Severity.INFO, "API connectivity checks skipped (use --live to run them)"))
                "tool_availability" -> checkToolAvailability(env, rows, finding)
                "skills_hub" -> checkSkillsHub(env, rows, finding)
                "memory_provider" -> checkMemoryProvider(env, rows, finding)
                "profiles" -> checkProfiles(env, rows, finding)
            }
            sections.add(SectionResult(def.title, rows, finding))
        }
        val report = Report(sections, shouldFix)
        val total = report.totalFinding()
        return DoctorResult(report, if (total.issues.isNotEmpty() || total.manualIssues.isNotEmpty()) 1 else 0)
    }
}
