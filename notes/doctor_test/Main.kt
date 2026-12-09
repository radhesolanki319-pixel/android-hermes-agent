package doctorTest

import com.hermes.agent.tools.Doctor

/** JSON string escape (compare.py CASE lines ke liye). */
fun jq(v: Any?): String = when (v) {
    null -> "null"
    is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        .replace("\r", "\\r").replace("\t", "\\t") + "\""
    is Number, is Boolean -> v.toString()
    is List<*> -> "[" + v.joinToString(",") { jq(it) } + "]"
    is Map<*, *> -> "{" + v.entries.joinToString(",") { (k, vv) -> jq(k.toString()) + ":" + jq(vv) } + "}"
    is Pair<*, *> -> "[" + jq(v.first) + "," + jq(v.second) + "]"
    else -> jq(v.toString())
}

fun case(tag: String, v: Any?) = println("CASE|$tag|${jq(v)}")
fun kt(tag: String, ok: Boolean, detail: Any? = null) =
    println("kt_$tag|${if (ok) "PASS" else "FAIL"}${if (detail != null) "|${jq(detail)}" else ""}")

class FakeEnv(
    var dirs: MutableSet<String> = mutableSetOf(""),
    var files: MutableMap<String, String> = mutableMapOf(),
    var sizes: MutableMap<String, Long> = mutableMapOf(),
    var headers: MutableMap<String, ByteArray> = mutableMapOf(),
    var envVars: MutableMap<String, String> = mutableMapOf(),
    var httpCodes: MutableMap<String, Int?> = mutableMapOf(),
    var lastHeaders: MutableMap<String, Map<String, String>> = mutableMapOf(),
    var zeroed: MutableSet<String> = mutableSetOf(),
    var free: Long = 8L * 1024 * 1024 * 1024,
    var total: Long = 64L * 1024 * 1024 * 1024,
    var version: String = "0.1.0",
    var installer: String = "com.android.vending",
    var gateway: Boolean = false,
    var webView: Boolean = true,
    var skillsCount: Int? = 3799,
    var cronCount: Int? = 3,
    var sessionsCount: Int? = 5,
    var memoryProvider: String? = null,
    var oauth: MutableMap<String, Doctor.OAuthStatus> = mutableMapOf(),
    var tts: String? = null,
    var stt: String? = null,
    var modelProvider: String? = "free_llm",
    var profileList: List<String> = listOf("default"),
    var cacheSizes: List<Pair<String, Long>> = emptyList(),
) : Doctor.DoctorEnv {
    override fun dirExists(rel: String) = rel in dirs
    override fun createDir(rel: String): Boolean {
        dirs.add(rel)
        return true
    }

    override fun fileExists(rel: String) = rel in files || rel in sizes
    override fun readText(rel: String) = files[rel]
    override fun writeText(rel: String, content: String): Boolean {
        files[rel] = content
        return true
    }
    override fun fileSize(rel: String) = sizes[rel]
    override fun readHeaderBytes(rel: String, length: Int) = headers[rel]?.copyOf(minOf(length, headers[rel]!!.size))
    override fun freeBytes() = free
    override fun totalBytes() = total
    override fun envVar(name: String) = envVars[name]
    override fun httpGet(url: String, headers: Map<String, String>): Int? {
        lastHeaders[url] = headers
        return httpCodes[url]
    }

    override fun appVersion() = version
    override fun installerName() = installer
    override fun gatewayRunning() = gateway
    override fun webViewAvailable() = webView
    override fun skillsIndexCount() = skillsCount
    override fun cronJobsCount() = cronCount
    override fun sessionsCount() = sessionsCount
    override fun memoryProviderName() = memoryProvider
    override fun oauthStatus(provider: String) = oauth[provider] ?: Doctor.OAuthStatus(false)
    override fun ttsProvider() = tts
    override fun sttProvider() = stt
    override fun configuredModelProvider() = modelProvider
    override fun profiles() = profileList
    override fun cacheDirSizes() = cacheSizes
    override fun isZeroedDb(rel: String) = rel in zeroed
}

fun main() {
    // ── Finding merge + summary ──
    run {
        val a = Doctor.Finding().apply { issues.add("fix me"); fixed = 2 }
        val b = Doctor.Finding().apply { manualIssues.add("manual"); fixed = 1 }
        a.merge(b)
        case("finding_merge", mapOf("issues" to a.issues, "manual" to a.manualIssues, "fixed" to a.fixed))
    }
    run {
        val mk = { issues: List<String>, manual: List<String>, fixed: Int, shouldFix: Boolean ->
            val total = Doctor.Finding().apply {
                issues.forEach { this.issues.add(it) }
                manual.forEach { this.manualIssues.add(it) }
                this.fixed = fixed
            }
            Doctor.Report(
                listOf(Doctor.SectionResult(null, emptyList(), total)), shouldFix,
            ).renderSummary()
        }
        case("summary_fix_remaining", mk(listOf("a", "b"), listOf("c"), 2, true))
        case("summary_fix_clean", mk(emptyList(), emptyList(), 2, true))
        case("summary_found_tip", mk(listOf("a"), emptyList(), 0, false))
        case("summary_found_nofix_tip", mk(listOf("a"), listOf("b"), 0, true))
        case("summary_clean", mk(emptyList(), emptyList(), 0, false))
    }
    // ── check_bool ──
    run {
        val rows = mutableListOf<Doctor.Row>()
        val r1 = Doctor.checkBool(rows, true, "ok-t" to "ok-d", "bad-t" to "bad-d")
        val r2 = Doctor.checkBool(rows, false, "ok-t" to "ok-d", "bad-t" to "bad-d")
        val r3 = Doctor.checkBool(rows, false, "ok-t" to "ok-d", "bad-t" to "bad-d", fail = true)
        case(
            "check_bool",
            mapOf(
                "returns" to listOf(r1, r2, r3),
                "rows" to rows.map { listOf(it.severity.name, it.text, it.detail) },
            ),
        )
    }
    // ── ensure_dir ──
    run {
        val f = Doctor.Finding()
        val rows = mutableListOf<Doctor.Row>()
        Doctor.ensureDir(f, rows, false, true, { true }, "exists", "created", "missing")
        Doctor.ensureDir(f, rows, true, false, { true }, "exists", "created", "missing")
        Doctor.ensureDir(f, rows, false, false, { true }, "exists", "created", "missing")
        case(
            "ensure_dir",
            mapOf(
                "fixed" to f.fixed,
                "rows" to rows.map { listOf(it.severity.name, it.text, it.detail) },
            ),
        )
        val f2 = Doctor.Finding()
        val rows2 = mutableListOf<Doctor.Row>()
        Doctor.ensureDir(f2, rows2, true, false, { false }, "exists", "created", "missing")
        kt(
            "ensure_dir_create_fail",
            rows2.size == 1 && rows2[0].severity == Doctor.Severity.WARN && rows2[0].detail == "(could not create)" && f2.fixed == 0,
            rows2.map { listOf(it.severity.name, it.text, it.detail) },
        )
    }
    // ── warn_on_error ──
    run {
        val rows = mutableListOf<Doctor.Row>()
        val v = Doctor.warnOnError(rows, "oops {e}", "({e})") { 42 }
        val v2 = Doctor.warnOnError(rows, "boom {e}", "({e})") { throw RuntimeException("kaboom") }
        val v3 = Doctor.warnOnError(rows, "", "({e})") { throw RuntimeException("silent") }
        case(
            "warn_on_error",
            mapOf(
                "values" to listOf(v, v2, v3),
                "rows" to rows.map { listOf(it.severity.name, it.text, it.detail) },
            ),
        )
    }
    // ── classify_http ──
    run {
        val cases = listOf(
            Triple(200, "K", "pass"), Triple(201, "K", "pass"), Triple(204, "K", "pass"),
            Triple(301, "K", "fail"), Triple(401, "MY_KEY", "fail"), Triple(403, "MY_KEY", "fail"),
            Triple(404, "K", "fail"), Triple(429, "K", "fail"), Triple(500, "K", "fail"),
        )
        case(
            "classify_http",
            cases.map { (code, hint, _) ->
                val r = Doctor.classifyHttp("N", code, hint)
                listOf(code, r.status.name.lowercase(), r.detail)
            } + listOf(
                listOf(null, Doctor.classifyHttp("N", null, "K").status.name.lowercase(), Doctor.classifyHttp("N", null, "K").detail),
            ),
        )
    }
    // ── keyed_probe ──
    run {
        val env = FakeEnv(
            envVars = mutableMapOf("FIRECRAWL_API_KEY" to "k123"),
            httpCodes = mutableMapOf("https://api.firecrawl.dev/v2/team/credit-usage" to 200),
        )
        val skip = Doctor.keyedProbe("FAL", "https://fal.ai/api/models?page=1", "FAL_KEY", "Key", env)
        val pass = Doctor.keyedProbe("Firecrawl", "https://api.firecrawl.dev/v2/team/credit-usage", "FIRECRAWL_API_KEY", "Bearer", env)
        env.httpCodes["https://api.firecrawl.dev/v2/team/credit-usage"] = 401
        val fail = Doctor.keyedProbe("Firecrawl", "https://api.firecrawl.dev/v2/team/credit-usage", "FIRECRAWL_API_KEY", "Bearer", env)
        case(
            "keyed_probe",
            mapOf(
                "skip" to listOf(skip.status.name.lowercase(), skip.detail),
                "pass" to listOf(pass.status.name.lowercase(), pass.detail),
                "fail" to listOf(fail.status.name.lowercase(), fail.detail),
                "auth_header" to (env.lastHeaders["https://api.firecrawl.dev/v2/team/credit-usage"] ?: emptyMap<String, String>()),
            ),
        )
    }
    // ── audio_probe ──
    run {
        val env = FakeEnv(
            envVars = mutableMapOf("OPENAI_API_KEY" to "sk-x", "ELEVENLABS_API_KEY" to "xi-k"),
            httpCodes = mutableMapOf("https://api.openai.com/v1/models" to 200, "https://api.elevenlabs.io/v1/voices" to 401),
        )
        val results = listOf(
            Doctor.audioProbe("tts", "", env),
            Doctor.audioProbe("tts", "edge", env),
            Doctor.audioProbe("tts", "piper", env),
            Doctor.audioProbe("tts", "azure", env),
            Doctor.audioProbe("tts", "openai", env),
            Doctor.audioProbe("stt", "elevenlabs", env),
            Doctor.audioProbe("tts", "groq", env),
        )
        case(
            "audio_probe",
            results.map { listOf(it.name, it.status.name.lowercase(), it.detail) },
        )
        case("audio_probe_xi_header", env.lastHeaders["https://api.elevenlabs.io/v1/voices"] ?: emptyMap<String, String>())
    }
    // ── login_row ──
    run {
        val rows = mutableListOf<Doctor.Row>()
        val a = Doctor.loginRow(rows, "Nous Portal auth", true, null)
        val b = Doctor.loginRow(rows, "OpenAI Codex auth", false, "token expired", showError = true)
        val c = Doctor.loginRow(rows, "MiniMax OAuth", false, null, "(logged in, region=global)", showError = true)
        case(
            "login_row",
            mapOf(
                "returns" to listOf(a, b, c),
                "rows" to rows.map { listOf(it.severity.name, it.text, it.detail) },
            ),
        )
    }
    // ── format_bytes ──
    run {
        case(
            "format_bytes",
            listOf(0L, 1L, 1023L, 1024L, 1536L, 1234567L, 2L * 1024 * 1024 * 1024, 3L * 1024 * 1024 * 1024 * 1024).map {
                Doctor.formatBytes(it)
            } + listOf(Doctor.formatBytes(null)),
        )
    }
    // ── unpruned_cache_hogs ──
    run {
        val entries = listOf(
            "scratch" to 500L, "terminal" to 500L, "campaign" to 200L,
            "small" to 50L, "big" to 900L, "edge" to 100L,
        )
        case("cache_hogs", Doctor.unprunedCacheHogs(entries, minBytes = 100L))
    }
    // ── tables (verbatim) ──
    case("provider_env_hints", Doctor.providerEnvHints)
    case(
        "keyed_probes",
        Doctor.keyedProbes.entries.sortedBy { it.key }.map { (k, v) -> listOf(k, v.first, v.second, v.third) },
    )
    case("local_audio_providers", Doctor.localAudioProviders.sorted())
    case(
        "audio_probes",
        Doctor.audioProbes.entries.sortedBy { it.key }.map { (k, v) -> listOf(k, v.first, v.second, v.third) },
    )
    case("check_titles", Doctor.checkDefs.map { it.title })
    case("check_count", Doctor.checkDefs.size)
    // ── runDoctor (Kotlin-only: poori run ka assembly) ──
    run {
        val healthy = FakeEnv(
            files = mutableMapOf(
                "config.yaml" to "model:\n  provider: free_llm\n",
                "SOUL.md" to "# Hermes\n\nYou are Hermes.\n",
                "memories/MEMORY.md" to "hello",
                "memories/USER.md" to "Radhe",
            ),
            sizes = mutableMapOf("state.db" to 8192L),
            headers = mutableMapOf("state.db" to "SQLite format 3\u0000rest-of-header".toByteArray(Charsets.UTF_8)),
            dirs = mutableSetOf("", "cron", "sessions", "logs", "skills", "memories", "checkpoints"),
            envVars = mutableMapOf("OPENAI_API_KEY" to "sk-x", "ELEVENLABS_API_KEY" to "xi-k"),
            oauth = mutableMapOf("nous" to Doctor.OAuthStatus(true), "codex" to Doctor.OAuthStatus(true), "minimax" to Doctor.OAuthStatus(true, region = "global"), "xai" to Doctor.OAuthStatus(false)),
        )
        val res = Doctor.run(healthy, shouldFix = false, live = false)
        kt("run_healthy_exit0", res.exitCode == 0, res.exitCode)
        kt("run_sections_28", res.report.sections.size == 28, res.report.sections.size)
        kt("run_healthy_clean", res.report.totalFinding().isClean())
        val broken = FakeEnv(
            dirs = mutableSetOf(""),
            sizes = mutableMapOf("state.db" to 0L),
            zeroed = mutableSetOf("state.db"),
            files = mutableMapOf(),
            free = 50L * 1024 * 1024,
            modelProvider = null,
            profileList = emptyList(),
            skillsCount = null,
            cronCount = null,
        )
        val res2 = Doctor.run(broken, shouldFix = false, live = false)
        kt("run_broken_exit1", res2.exitCode == 1, res2.exitCode)
        kt("run_broken_has_issues", res2.report.totalFinding().remaining().isNotEmpty(), res2.report.totalFinding().remaining())
    }
}
