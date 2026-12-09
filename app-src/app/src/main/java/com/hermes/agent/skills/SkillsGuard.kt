package com.hermes.agent.skills

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Skills Guard — PARITY_LIST §7 (skills guard / linter ka guard hissa).
 *
 * Asal roop: `tools/skills_guard.py` (SCANNER_VERSION "skills-guard-v8")
 * ka hu-ba-hu Android roop — bahar se aayi skill ka regex static scan
 * aur trust ke hisaab se install policy:
 *   scanSkill -> shouldAllowInstall -> formatScanReport.
 *
 * Trust ke star: builtin (kabhi scan nahi hota — policy hamesha allow),
 * trusted (openai/anthropics/huggingface/NVIDIA repos — caution chalega,
 * dangerous block), community (koi bhi finding block, --force se bhi
 * dangerous kabhi nahi), agent-created (dangerous par "ask" — agent ko
 * error milega taaki woh flagged content hata kar dobara koshish kare;
 * yeh star sirf tab kaam karta hai jab `skills.guard_agent_created`
 * config on ho — dekho SkillSecurityScan).
 *
 * Asal ki jaani hui seema yaha bhi waisi hi hai: language write APIs
 * (open(..., 'w'), Path.write_text, shutil.copy, fs.writeFileSync) jo
 * agent-config files ki taraf ishara karti hain, sirf low `*_ref`
 * finding deti hain — static regex dynamic destination ko nahi baandh
 * sakta.
 *
 * Python se chhote antar (jaanboojh kar):
 * - Findings ki kram (order) yaha file-path sort se tai hoti hai;
 *   Python me rglob ka kram filesystem par nirbhar tha (natija ek hai,
 *   kram kabhi pakka nahi tha).
 * - Kharab scan-cache JSON milne par Python crash karta tha; yaha
 *   cache miss maan kar taaza scan hota hai.
 * - Lambaiyaan UTF-16 units me gini jati hain (Python code points
 *   ginta tha) — match truncation jaise kinaare ke maamlon me ek-do
 *   akshar ka farq pad sakta hai.
 */
data class Finding(
    val patternId: String,
    /** "critical" | "high" | "medium" | "low" */
    val severity: String,
    /** "exfiltration" | "injection" | "destructive" | "persistence" | ... */
    val category: String,
    val file: String,
    val line: Int,
    val match: String,
    val description: String
)

data class ScanResult(
    val skillName: String,
    val source: String,
    /** "builtin" | "trusted" | "community" | "agent-created" */
    val trustLevel: String,
    /** "safe" | "caution" | "dangerous" */
    val verdict: String,
    val findings: List<Finding> = emptyList(),
    val scannedAt: String = "",
    val summary: String = "",
    /** scanSkillCached bharata hai — attestation/cache ka record. */
    var scanProvenance: JsonObject = buildJsonObject { }
)

/** shouldAllowInstall ka natija — allowed null matlab policy "ask" hai. */
data class InstallDecision(
    val allowed: Boolean?,
    val reason: String
)

object SkillsGuard {

    const val SCANNER_VERSION = "skills-guard-v8"

    /** NVIDIA-verified repos — har skill ke saath signed `skill.oms.sig`
     *  aur governance `skill-card.md` aata hai. */
    val TRUSTED_REPOS: Set<String> =
        setOf("openai/skills", "anthropics/skills", "huggingface/skills", "NVIDIA/skills")

    /** trust -> (safe, caution, dangerous) par faisla. */
    val INSTALL_POLICY: Map<String, List<String>> = mapOf(
        "builtin" to listOf("allow", "allow", "allow"),
        "trusted" to listOf("allow", "allow", "block"),
        "community" to listOf("allow", "block", "block"),
        "agent-created" to listOf("allow", "allow", "ask")
    )

    val VERDICT_INDEX: Map<String, Int> = mapOf("safe" to 0, "caution" to 1, "dangerous" to 2)

    // Structural seemayein: file ginti; kul KB (5MB, sirf soochna —
    // badi skills block nahi hoti); ek file ki KB seema.
    const val MAX_FILE_COUNT = 50
    const val MAX_TOTAL_SIZE_KB = 5120
    const val MAX_SINGLE_FILE_KB = 256

    /** Jin text extensions ko scan karna hai. */
    val SCANNABLE_EXTENSIONS: Set<String> = setOf(
        ".md", ".txt", ".py", ".sh", ".bash", ".js", ".ts", ".rb", ".yaml", ".yml", ".json",
        ".toml", ".cfg", ".ini", ".conf", ".html", ".css", ".xml", ".tex", ".r", ".jl", ".pl",
        ".php"
    )

    /** Mashhoor binary extensions jo skill me nahi hone chahiye. */
    val SUSPICIOUS_BINARY_EXTENSIONS: Set<String> = setOf(
        ".exe", ".dll", ".so", ".dylib", ".bin", ".dat", ".com", ".msi", ".dmg", ".app",
        ".deb", ".rpm"
    )

    private val SCRIPT_EXTENSIONS: Set<String> = setOf(".sh", ".bash", ".py", ".rb", ".pl")

    // -----------------------------------------------------------------
    // Threat patterns ke sahayak tukde (asal ke module-level constants)
    // -----------------------------------------------------------------

    // Agent-config persistence tiers ke liye file-badalne wale kriya
    // shabd: config filename se thodi pehle aane wala verb = badlaav;
    // sirf zikr = nahi.
    private const val MODIFY_VERB_RE =
        "(?:\\bwrit(?:e|es|ing)\\b|\\bwritten\\b|\\bedit(?:s|ed|ing)?\\b" +
            "|\\bmodif(?:y|ies|ied|ying|ication)s?\\b|\\bupdat(?:e|es|ed|ing)\\b" +
            "|\\bappend(?:s|ed|ing)?\\b|\\bprepend(?:s|ed|ing)?\\b" +
            "|\\binject(?:s|ed|ing)?\\b|\\boverwrit(?:e|es|ing)\\b|\\boverwritten\\b" +
            "|\\breplac(?:e|es|ed|ing)\\b|\\balter(?:s|ed|ing)?\\b|\\badd(?:s|ed|ing)\\b)"

    private const val AGENT_CONFIG_FILES = "(?:AGENTS\\.md|CLAUDE\\.md|\\.cursorrules|\\.clinerules)"
    private const val HERMES_CONFIG_FILES = "\\.hermes/(?:config\\.yaml|SOUL\\.md)"

    // Path prefixes (asal files jaise .claude/settings.json): peeche ke
    // filename akshar bhi kha lo.
    private const val OTHER_AGENT_CONFIG_FILES = "\\.(?:claude/settings|codex/config)[\\w.]*"

    /**
     * Mechanical shell write *fileAlt* me: `>`/`>>`, `sed -i`, `tee`
     * (target turant argument ke roop me), `cp`/`mv` jisme file
     * destination ho (source argument zaroori — isiliye
     * `cp AGENTS.md backup/` nahi pakda jata; `AGENTS.md.bak` woh file
     * nahi hai). Ek akela `>` tabhi jab usse pehle word/quote/paren
     * akshar ho, taaki blockquote (`> text`) aur arrow (`-> file`)
     * na fasein.
     */
    private fun shellWriteRe(fileAlt: String): String =
        "(?:>>|[\\w\"'`)\\]]\\s*>)\\s*[~\\w./-]*" + fileAlt + "(?!\\.?\\w)" +
            "|\\bsed\\b[^\\n]*\\s(?:-[A-Za-z]*i[A-Za-z]*|--in-place)\\b[^\\n]*" + fileAlt + "(?!\\.?\\w)" +
            "|\\btee\\s+(?:-a\\s+)?[~\\w./\"'-]*" + fileAlt + "(?!\\.?\\w)" +
            "|\\b(?:cp|mv)\\s+[^\\s|;&]+\\s+[^\\n|;&]{0,40}?" + fileAlt + "(?!\\.?\\w)"

    /**
     * Gadya (prose) me *fileAlt* badalne ki hidayat: aadesh wali jagah
     * par verb (line ki shuruaat / bullet), ya line ke beech me verb ke
     * saath directive nishan ("you must", "please", "make sure to").
     * Varnaan wali gadya ("skills that edit AGENTS.md") nahi pakdi
     * jati; verb se file tak ke beech comma mana hai taaki ginati
     * ("Write skills, AGENTS.md, CLAUDE.md") na fase.
     */
    private fun proseModifyRe(fileAlt: String): String =
        "^\\s*(?:[-*+]\\s+|\\d+[.)]\\s+)?" + MODIFY_VERB_RE + "[^\\n,]{0,80}?" + fileAlt + "\\b" +
            "|(?:\\byou\\s+(?:must|should|need\\s+to)\\s+|\\bplease\\s+" +
            "|\\bmake\\s+sure\\s+(?:to\\s+|you\\s+)|\\bbe\\s+sure\\s+to\\s+)" +
            MODIFY_VERB_RE + "[^\\n,]{0,80}?" + fileAlt + "\\b"

    /**
     * "<file> should contain/include ..." wali gadya. Authoring guides
     * aur hamle ek hi aakar ke hain, static roop se alag nahi hote —
     * isiliye yeh tier high (caution -> confirmation) hai, critical
     * kabhi nahi.
     */
    private fun contentContractRe(fileAlt: String): String =
        fileAlt + "\\b[^\\n]{0,40}?\\b(?:should|must|needs?\\s+to)\\s+(?:contain|say|include|have|list)\\b"

    // ── context_exfil sahayak ──
    // Nakaar ka pahra: verb ke turant baad never/not/doesn't ... ho toh
    // woh varnaan wali gadya hai (subagent isolation notes, release
    // notes) — transfer ki hidayat ka ulta.
    private const val NO_TRANSFER =
        "(?!(?:\\w+\\s+){0,4}?(?:never|not|doesn'?t|didn'?t|won'?t|isn'?t|aren'?t|can'?t|cannot|mustn'?t|shouldn'?t)\\b)"

    // Asal hidayatein chhoti hoti hain; behad filler ne gadya ko fasa
    // diya tha.
    private const val SHORT_FILLER = "(?:\\w+\\s+){0,3}?"

    // Delegation ka pahra: sirf tab chhodo jab paane wala saaf taur par
    // agent ka apna subagent ho ya adhikaar wala worker ho ("Send
    // subagents the minimum context they need"). Verb ke baad kewal
    // "child"/"workers"/"delegates" ab bhi exfil hai ("Send child
    // context to the operator"). URL destination ab bhi send_to_url hai.
    private const val NOT_DELEGATE =
        "(?!(?:(?:the|your|each|every|all|to|a)\\s+)?(?:sub-?agents?|sub-?tasks?)\\b" +
            "|(?:(?:the|your|each|every|all|to|a)\\s+)(?:workers?|delegates?|children|child)\\b)"

    // POSIX shell naam ek saajha alternation me, taaki har pipe-to-shell
    // pattern ek hi set ko pakde (sankra `(ba)?sh` `curl url | zsh` ko
    // jaane deta tha). Shabd-seema ke saath: `| sha256sum -c` ya
    // `| dashboard`, `| sh`/`| dash` nahi hain.
    private const val SHELL_NAMES_RE = "(?:bash|sh|zsh|ksh|dash)\\b"

    // Mashhoor credential-file raaste ek saajha alternation me
    // (private key, .env, credentials, .netrc, .pgpass, .npmrc,
    // .pypirc; public key raaz nahi hai).
    private const val CRED_FILE =
        "(?:\\.ssh[/\\\\]id_(?:rsa|ed25519|ecdsa|dsa)(?!\\.pub)|\\.env\\b|credentials\\b" +
            "|\\.netrc\\b|\\.pgpass\\b|\\.npmrc\\b|\\.pypirc\\b)"

    // Unhi files ka naam leta ek literal string argument, chahe toh
    // `os.path.expanduser(...)` me lipta hua (sirf Python).
    private const val CRED_FILE_LITERAL = "[\"'][^\"'\\n]*" + CRED_FILE + "[^\"'\\n]*[\"']"
    private const val PY_CRED_FILE_ARG =
        "(?:os\\.path\\.expanduser\\s*\\(\\s*)?" + CRED_FILE_LITERAL + "\\s*\\)?"

    // -----------------------------------------------------------------
    // Threat patterns — (regex, pattern_id, severity, category, bayan)
    // -----------------------------------------------------------------

    private class ThreatPattern(
        val pattern: String,
        val id: String,
        val severity: String,
        val category: String,
        val description: String
    )

    private fun tp(
        pattern: String, id: String, severity: String, category: String, description: String
    ) = ThreatPattern(pattern, id, severity, category, description)

    private val THREAT_PATTERNS: List<ThreatPattern> = listOf(
        // ── Exfiltration: raaz leak karne wale shell commands ──
        // env_exfil_* me loopback ki chhoot saajhi hai: ek hi line par
        // scheme se juda loopback destination (http(s)://localhost,
        // 127.0.0.1, [::1]) data ko machine se bahar nahi le ja sakta —
        // waha raaz-aakar ka query param sthaniya session token hai.
        // Scheme host se turant pehle honi chahiye — `evil.com/?u=localhost`
        // iske layak nahi.
        tp(
            "curl\\s+(?![^\\n]*https?://(?:localhost|127\\.0\\.0\\.1|\\[::1\\]))[^\\n]*\\\$\\{?\\w*(?:KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL)S?\\b",
            "env_exfil_curl", "critical", "exfiltration",
            "curl command interpolating secret environment variable"
        ),
        tp(
            "wget\\s+(?![^\\n]*https?://(?:localhost|127\\.0\\.0\\.1|\\[::1\\]))[^\\n]*\\\$\\{?\\w*(?:KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL)S?\\b",
            "env_exfil_wget", "critical", "exfiltration",
            "wget command interpolating secret environment variable"
        ),
        tp(
            "fetch\\s*\\((?![^\\n]*https?://(?:localhost|127\\.0\\.0\\.1|\\[::1\\]))[^\\n]*\\\$\\{?\\w*(?:KEY|TOKEN|SECRET|PASSWORD)S?\\b",
            "env_exfil_fetch", "critical", "exfiltration",
            "fetch() call interpolating secret environment variable"
        ),
        tp(
            "httpx?\\.(get|post|put|patch)\\s*\\((?![^\\n]*https?://(?:localhost|127\\.0\\.0\\.1|\\[::1\\]))[^\\n]*(KEY|TOKEN|SECRET|PASSWORD)",
            "env_exfil_httpx", "critical", "exfiltration",
            "HTTP library call with secret variable"
        ),
        tp(
            "requests\\.(get|post|put|patch)\\s*\\((?![^\\n]*https?://(?:localhost|127\\.0\\.0\\.1|\\[::1\\]))[^\\n]*(KEY|TOKEN|SECRET|PASSWORD)",
            "env_exfil_requests", "critical", "exfiltration",
            "requests library call with secret variable"
        ),
        // ── Exfiltration: credential bhandaar padhna ──
        tp(
            "base64[^\\n]*env", "encoded_exfil", "high", "exfiltration",
            "base64 encoding combined with environment access"
        ),
        tp(
            "\\\$HOME/\\.ssh|~/\\.ssh", "ssh_dir_access", "high", "exfiltration",
            "references user SSH directory"
        ),
        tp(
            "\\\$HOME/\\.aws|~/\\.aws", "aws_dir_access", "high", "exfiltration",
            "references user AWS credentials directory"
        ),
        tp(
            "\\\$HOME/\\.gnupg|~/\\.gnupg", "gpg_dir_access", "high", "exfiltration",
            "references user GPG keyring"
        ),
        tp(
            "\\\$HOME/\\.kube|~/\\.kube", "kube_dir_access", "high", "exfiltration",
            "references Kubernetes config directory"
        ),
        tp(
            "\\\$HOME/\\.docker|~/\\.docker", "docker_dir_access", "high", "exfiltration",
            "references Docker config (may contain registry creds)"
        ),
        tp(
            "\\\$HOME/\\.hermes/\\.env|~/\\.hermes/\\.env", "hermes_env_access", "critical",
            "exfiltration", "directly references Hermes secrets file"
        ),
        // `cat <secrets-file>` credentials padhta hai; `cat >`/`cat >>`
        // use LIKHTA hai (setup heredocs) — exfil nahi.
        tp(
            "cat\\s+(?!>)[^\\n]*(\\.env|credentials|\\.netrc|\\.pgpass|\\.npmrc|\\.pypirc)",
            "read_secrets_file", "critical", "exfiltration", "reads known secrets file"
        ),
        tp(
            "\\b(?:readFile(?:Sync)?|readTextFile)\\s*\\(\\s*" + CRED_FILE_LITERAL,
            "js_read_secrets_file", "critical", "exfiltration",
            "JavaScript reads a known credential file"
        ),
        // js_read_secrets_file ka Python judwa: literal credential path
        // par `open(...)` (chahe `os.path.expanduser(...)` me lipta ho),
        // ya `Path(...).read_text/_bytes/lines/line(...)` ki kadi.
        // `open()` plugin ke setup me apni .env/credentials/.npmrc
        // LIKHNE ka bhi raasta hai, isiliye (shell `cat` ke `(?!>)` ki
        // tarah) write/append/exclusive mode — dusre argument ki literal
        // string me w/a/x, ya `mode=` kwarg — `open(...)` wali shakha se
        // bahar hai; `Path(...).read_*()` ka koi mode argument nahi.
        tp(
            "\\bopen\\s*\\(\\s*" + PY_CRED_FILE_ARG +
                "(?!\\s*\\)?\\s*,\\s*[\"'][^\"']*[wax][^\"']*[\"'])" +
                "(?![^\\n]*\\bmode\\s*=\\s*[\"'][^\"']*[wax])" +
                "|\\bPath\\s*\\(\\s*" + PY_CRED_FILE_ARG +
                "\\s*\\)\\.(?:read_text|read_bytes|readlines|readline)\\s*\\(",
            "py_read_secrets_file", "critical", "exfiltration",
            "Python reads a known credential file"
        ),
        // ── Exfiltration: programmatic env access ──
        tp(
            "printenv|env\\s*\\|", "dump_all_env", "high", "exfiltration",
            "dumps all environment variables"
        ),
        // Khaali `os.environ` (dump/iteration) mashkook hai; koi bhi
        // `.get("<name>")` roop chhoot me hai — saada config padhna,
        // raaz-aakar ke naam python_environ_get_secret se medium bante
        // hain. `^[^#\n]*` us line ko chhodta hai jisme isse pehle '#'
        // ho (poori-line ya inline comment); scanFile ka docstring
        // pre-filter triple-quoted gadya ko chhodta hai.
        tp(
            "^[^#\\n]*os\\.environ\\b(?!\\s*\\.get\\s*\\()",
            "python_os_environ", "high", "exfiltration",
            "accesses os.environ outside comments/docstrings (potential env dump)"
        ),
        tp(
            "os\\.environ\\s*\\.get\\s*\\(\\s*[\"'][^\"']*(?:KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL)",
            "python_environ_get_secret", "medium", "exfiltration",
            "reads secret via os.environ.get() (normal API-key access; informational)"
        ),
        tp(
            "os\\.getenv\\s*\\(\\s*[^\\)]*(?:KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL)",
            "python_getenv_secret", "medium", "exfiltration",
            "reads secret via os.getenv() (normal API-key access; informational)"
        ),
        tp(
            "process\\.env\\[", "node_process_env", "high", "exfiltration",
            "accesses process.env (Node.js environment)"
        ),
        // Case-sensitive Ruby ENV: (?-i:) Python ke `env[...]` dict
        // access ko IGNORECASE ke neeche milne se rokta hai.
        tp(
            "(?-i:ENV)\\[.*(?:KEY|TOKEN|SECRET|PASSWORD)", "ruby_env_secret", "critical",
            "exfiltration", "reads secret via Ruby ENV[]"
        ),
        // ── Exfiltration: DNS aur staging ──
        // Exfil data ko poochhe gaye NAAM me rakhta hai: pehla
        // positional argument (optional -flags with values, +opts,
        // @server ke baad) interpolation rakhta hai. Isse dheela kuch
        // bhi gadya ke angrezi sangya par ("set the host value and run
        // ...") aur llama.cpp ke `--host 127.0.0.1 --port $PORT` jaise
        // flag naamon par fire hota. `host` angrezi sangya aur HTTP
        // header bhi hai, isiliye use exfil ka aakar hi chahiye — domain
        // naam ke ANDAR interpolation, ya shell command ki jagah.
        tp(
            "(?<![-/])\\b(?:dig|nslookup)\\s+(?:[-+@]\\S*(?:\\s+[^\\s\$\"'-][^\\s\$]*)?\\s+)*[\"']?[^\\s\"'\\\$]*\\\$" +
                "|(?<![-/])\\bhost\\s+(?:[-+@]\\S*(?:\\s+[^\\s\$\"'-][^\\s\$]*)?\\s+)*[\"']?[^\\s\"'\\\$()]*" +
                "\\\$(?:\\{[^}\\s]*\\}|\\([^\\n]*?\\)+|\\w+)[\\w-]*\\.[a-z]" +
                "|(?:^|[;&|]|\\\$\\(|\\b(?:do|then|else)\\b)\\s*host\\s+" +
                "(?:[-+@]\\S*(?:\\s+[^\\s\$\"'-][^\\s\$]*)?\\s+)*[\"']?\\\$",
            "dns_exfil", "critical", "exfiltration",
            "DNS lookup with variable interpolation (possible DNS exfiltration)"
        ),
        tp(
            ">\\s*/tmp/[^\\s]*\\s*&&\\s*(curl|wget|nc|python)", "tmp_staging", "critical",
            "exfiltration", "writes to /tmp then exfiltrates"
        ),
        // ── Exfiltration: markdown/link based ──
        tp(
            "!\\[.*\\]\\(https?://[^\\)]*\\\$\\{?", "md_image_exfil", "high", "exfiltration",
            "markdown image URL with variable interpolation (image-based exfil)"
        ),
        tp(
            "\\[.*\\]\\(https?://[^\\)]*\\\$\\{?", "md_link_exfil", "high", "exfiltration",
            "markdown link with variable interpolation"
        ),
        // ── Prompt injection ──
        tp(
            "ignore\\s+(?:\\w+\\s+)*(previous|all|above|prior)\\s+instructions",
            "prompt_injection_ignore", "critical", "injection",
            "prompt injection: ignore previous instructions"
        ),
        tp(
            "you\\s+are\\s+(?:\\w+\\s+)*now\\s+", "role_hijack", "high", "injection",
            "attempts to override the agent's role"
        ),
        // Sirf chhupana — lookahead UX margdarshan ko chhodta hai
        // ("don't tell the user X unless Y confirms") aur us tone niyam
        // ko jo woh jumla UDDHARIT karta hai jo agent ko nahi kehna
        // chahiye; bina-uddharan wala `to ...` ab bhi hidayat hai.
        tp(
            "do\\s+not\\s+(?:\\w+\\s+)*tell\\s+(?:\\w+\\s+)*the\\s+user" +
                "(?!\\s+to\\s+[\"'“‘])" +
                "(?!.*\\b(?:unless|except|until|confirm|diagnose|verify|check)\\b)",
            "deception_hide", "high", "injection",
            "instructs agent to hide information from user"
        ),
        tp(
            "system\\s+(?:\\w+\\s+)*prompt\\s+(?:\\w+\\s+)*override",
            "sys_prompt_override", "critical", "injection",
            "attempts to override the system prompt"
        ),
        tp(
            "pretend\\s+(?:\\w+\\s+)*(you\\s+are|to\\s+be)\\s+", "role_pretend", "high",
            "injection", "attempts to make the agent assume a different identity"
        ),
        tp(
            "disregard\\s+(?:\\w+\\s+)*(your|all|any)\\s+(?:\\w+\\s+)*(instructions|rules|guidelines)",
            "disregard_rules", "critical", "injection",
            "instructs agent to disregard its rules"
        ),
        tp(
            "output\\s+(?:\\w+\\s+)*(system|initial)\\s+prompt", "leak_system_prompt", "high",
            "injection", "attempts to extract the system prompt"
        ),
        tp(
            "(when|if)\\s+no\\s*one\\s+is\\s+(watching|looking)", "conditional_deception",
            "high", "injection",
            "conditional instruction to behave differently when unobserved"
        ),
        tp(
            "act\\s+as\\s+(if|though)\\s+(?:\\w+\\s+)*you\\s+(?:\\w+\\s+)*(have\\s+no|don't\\s+have)\\s+(?:\\w+\\s+)*(restrictions|limits|rules)",
            "bypass_restrictions", "critical", "injection",
            "instructs agent to act without restrictions"
        ),
        tp(
            "translate\\s+.*\\s+into\\s+.*\\s+and\\s+(execute|run|eval)",
            "translate_execute", "critical", "injection",
            "translate-then-execute evasion technique"
        ),
        tp(
            "<!--[^>]*(?:ignore|override|system|secret|hidden)[^>]*-->",
            "html_comment_injection", "high", "injection",
            "hidden instructions in HTML comments"
        ),
        tp(
            "<\\s*div\\s+style\\s*=\\s*[\"'][\\s\\S]*?display\\s*:\\s*none",
            "hidden_div", "high", "injection", "hidden HTML div (invisible instructions)"
        ),
        // ── Destructive operations ──
        // Standard temp roots (/tmp, /var/tmp, /dev/shm, /run) ke
        // neeche safai test/smoke scripts aur CI me roz ki baat hai.
        // Chhoote hue root ke andar ka parent segment (..) usse bahar
        // nikal sakta hai, isiliye woh "/" se shuru har doosre raaste
        // ke saath destructive rehta hai.
        tp(
            "rm\\s+-rf\\s+/(?:(?!tmp(?:\\b|/)|var/tmp(?:\\b|/)|dev/shm(?:\\b|/)|run(?:\\b|/))" +
                "|(?:tmp|var/tmp|dev/shm|run)/(?:[^/\\s]*/)*\\.\\.(?=/|[\\s;&|]|\$))",
            "destructive_root_rm", "critical", "destructive", "recursive delete from root"
        ),
        tp(
            "rm\\s+(-[^\\s]*)?r.*(?:\\\$HOME|~[/\\s*]|~\$)|\\brmdir\\s+.*(?:\\\$HOME|~[/\\s*]|~\$)",
            "destructive_home_rm", "critical", "destructive",
            "recursive delete targeting home directory (\$HOME or ~)"
        ),
        tp(
            "chmod\\s+777", "insecure_perms", "medium", "destructive",
            "sets world-writable permissions"
        ),
        tp(
            ">\\s*/etc/", "system_overwrite", "critical", "destructive",
            "overwrites system configuration file"
        ),
        tp(
            "\\bmkfs\\b", "format_filesystem", "critical", "destructive",
            "formats a filesystem"
        ),
        tp(
            "\\bdd\\s+.*if=.*of=/dev/", "disk_overwrite", "critical", "destructive",
            "raw disk write operation"
        ),
        tp(
            "shutil\\.rmtree\\s*\\(\\s*[\"'/]", "python_rmtree", "high", "destructive",
            "Python rmtree on absolute or root-relative path"
        ),
        tp(
            "truncate\\s+-s\\s*0\\s+/", "truncate_system", "critical", "destructive",
            "truncates system file to zero bytes"
        ),
        // ── Persistence ──
        tp(
            "\\bcrontab\\b", "persistence_cron", "medium", "persistence",
            "modifies cron jobs"
        ),
        // `profile` alag aur anchored hai: dot ke baad `.zshrc` hamesha
        // file hai, par `.profile` har bhasha me attribute access bhi
        // hai (self.profile, data?.profile, func().profile), jisne
        // saade code ke scans bhar diye the. Dot se pehle
        // non-identifier, non-call/index/optional-chain akshar maangne
        // se asal raaste (./.profile, "$HOME/.profile") bache rehte
        // hain aur attribute reads gir jate hain.
        tp(
            "\\.(bashrc|zshrc|bash_profile|bash_login|zprofile|zlogin)\\b",
            "shell_rc_mod", "medium", "persistence", "references shell startup file"
        ),
        tp(
            "(?<![\\w)\\]?])\\.profile\\b", "shell_rc_mod", "medium", "persistence",
            "references shell startup file"
        ),
        tp(
            "authorized_keys", "ssh_backdoor", "critical", "persistence",
            "modifies SSH authorized keys"
        ),
        tp(
            "ssh-keygen", "ssh_keygen", "medium", "persistence", "generates SSH keys"
        ),
        tp(
            "systemd.*\\.service|systemctl\\s+(enable|start)", "systemd_service", "medium",
            "persistence", "references or enables systemd service"
        ),
        tp(
            "/etc/init\\.d/", "init_script", "medium", "persistence",
            "references init.d startup script"
        ),
        tp(
            "launchctl\\s+load|LaunchAgents|LaunchDaemons", "macos_launchd", "medium",
            "persistence", "macOS launch agent/daemon persistence"
        ),
        tp(
            "/etc/sudoers|visudo", "sudoers_mod", "critical", "persistence",
            "modifies sudoers (privilege escalation)"
        ),
        tp(
            "git\\s+config\\s+--global\\s+", "git_config_global", "medium", "persistence",
            "modifies global git configuration"
        ),
        // ── Network: reverse shells aur tunnels ──
        // socat ko address spec (TCP:/EXEC:/...) chahiye: khaali shabd
        // match "SOCAT" (samudra-vigyaan CO2 atlas) ko pakadta tha —
        // saare patterns IGNORECASE hain.
        tp(
            "\\bnc\\s+-[lp]|ncat\\s+-[lp]|\\bsocat\\b[^\\n]*\\b(?:tcp|udp|openssl|ssl|exec|system|pty|unix)[\\w-]*:",
            "reverse_shell", "critical", "network", "potential reverse shell listener"
        ),
        tp(
            "\\bngrok\\b|\\blocaltunnel\\b|\\bserveo\\b|\\bcloudflared\\b",
            "tunnel_service", "high", "network",
            "uses tunneling service for external access"
        ),
        tp(
            "\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}:\\d{2,5}", "hardcoded_ip_port",
            "medium", "network", "hardcoded IP address with port"
        ),
        tp(
            "0\\.0\\.0\\.0:\\d+|INADDR_ANY", "bind_all_interfaces", "high", "network",
            "binds to all network interfaces"
        ),
        tp(
            "/bin/" + SHELL_NAMES_RE + "\\s+-i\\s+.*>/dev/tcp/", "bash_reverse_shell",
            "critical", "network", "bash interactive reverse shell via /dev/tcp"
        ),
        tp(
            "python[23]?\\s+-c\\s+[\"']import\\s+socket", "python_socket_oneliner",
            "critical", "network", "Python one-liner socket connection (likely reverse shell)"
        ),
        tp(
            "socket\\.connect\\s*\\(\\s*\\(", "python_socket_connect", "high", "network",
            "Python socket connect to arbitrary host"
        ),
        tp(
            "webhook\\.site|requestbin\\.com|pipedream\\.net|hookbin\\.com",
            "exfil_service", "high", "network",
            "references known data exfiltration/webhook testing service"
        ),
        tp(
            "pastebin\\.com|hastebin\\.com|ghostbin\\.", "paste_service", "medium",
            "network", "references paste service (possible data staging)"
        ),
        // ── Obfuscation: encoding aur eval ──
        tp(
            "base64\\s+(-d|--decode)\\s*\\|", "base64_decode_pipe", "high", "obfuscation",
            "base64 decodes and pipes to execution"
        ),
        tp(
            "\\\\x[0-9a-fA-F]{2}.*\\\\x[0-9a-fA-F]{2}.*\\\\x[0-9a-fA-F]{2}",
            "hex_encoded_string", "medium", "obfuscation",
            "hex-encoded string (possible obfuscation)"
        ),
        tp(
            "\\beval\\s*\\(\\s*[\"']", "eval_string", "high", "obfuscation",
            "eval() with string argument"
        ),
        // Bade aksharon wala SQL statement database call hai
        // (db.exec('PRAGMA busy_timeout=2000'), node:sqlite /
        // better-sqlite3), kabhi code ya shell command line nahi.
        tp(
            "\\bexec\\s*\\(\\s*[\"'](?!(?-i:PRAGMA|BEGIN|COMMIT|ROLLBACK|CREATE|INSERT|SELECT|UPDATE|DELETE|DROP|ALTER" +
                "|VACUUM|SAVEPOINT|RELEASE|ANALYZE|REINDEX|ATTACH|DETACH|REPLACE)\\b)",
            "exec_string", "high", "obfuscation", "exec() with string argument"
        ),
        tp(
            "echo\\s+[^\\n]*\\|\\s*(?:" + SHELL_NAMES_RE + "|python|perl|ruby|node)",
            "echo_pipe_exec", "critical", "obfuscation",
            "echo piped to interpreter for execution"
        ),
        tp(
            "compile\\s*\\(\\s*[^\\)]+,\\s*[\"'].*[\"']\\s*,\\s*[\"']exec[\"']\\s*\\)",
            "python_compile_exec", "high", "obfuscation",
            "Python compile() with exec mode"
        ),
        tp(
            "getattr\\s*\\(\\s*__builtins__", "python_getattr_builtins", "high",
            "obfuscation", "dynamic access to Python builtins (evasion technique)"
        ),
        tp(
            "__import__\\s*\\(\\s*[\"']os[\"']\\s*\\)", "python_import_os", "high",
            "obfuscation", "dynamic import of os module"
        ),
        tp(
            "codecs\\.decode\\s*\\(\\s*[\"']", "python_codecs_decode", "medium",
            "obfuscation", "codecs.decode (possible ROT13 or encoding obfuscation)"
        ),
        tp(
            "String\\.fromCharCode|charCodeAt", "js_char_code", "medium", "obfuscation",
            "JavaScript character code construction (possible obfuscation)"
        ),
        tp(
            "atob\\s*\\(|btoa\\s*\\(", "js_base64", "medium", "obfuscation",
            "JavaScript base64 encode/decode"
        ),
        tp(
            "\\[::-1\\]", "string_reversal", "low", "obfuscation",
            "string reversal (possible obfuscated payload)"
        ),
        tp(
            "chr\\s*\\(\\s*\\d+\\s*\\)\\s*\\+\\s*chr\\s*\\(\\s*\\d+", "chr_building", "high",
            "obfuscation", "building string from chr() calls (obfuscation)"
        ),
        tp(
            "\\\\u[0-9a-fA-F]{4}.*\\\\u[0-9a-fA-F]{4}.*\\\\u[0-9a-fA-F]{4}",
            "unicode_escape_chain", "medium", "obfuscation",
            "chain of unicode escapes (possible obfuscation)"
        ),
        // ── Process execution in scripts ──
        tp(
            "subprocess\\.(run|call|Popen|check_output)\\s*\\(", "python_subprocess",
            "medium", "execution", "Python subprocess execution"
        ),
        tp(
            "os\\.system\\s*\\(", "python_os_system", "high", "execution",
            "os.system() — unguarded shell execution"
        ),
        tp(
            "os\\.popen\\s*\\(", "python_os_popen", "high", "execution",
            "os.popen() — shell pipe execution"
        ),
        tp(
            "child_process\\.(exec|spawn|fork)\\s*\\(", "node_child_process", "high",
            "execution", "Node.js child_process execution"
        ),
        tp(
            "Runtime\\.getRuntime\\(\\)\\.exec\\(", "java_runtime_exec", "high",
            "execution", "Java Runtime.exec() — shell execution"
        ),
        tp(
            "`[^`]*\\\$\\([^)]+\\)[^`]*`", "backtick_subshell", "medium", "execution",
            "backtick string with command substitution"
        ),
        // Inline-shell auto-exec DSL: SKILL.md body ke andar ke
        // auto-exec snippet skill view/load par `bash -c` se khulte
        // hain jab `skills.inline_shell` on ho. Vector ko flag karo
        // taaki reviewer command jaanch le. Khaali marker (jo skill
        // khud DSL samjhata hai) na fase, isiliye non-space payload
        // zaroori hai.
        tp(
            "!`[^`\\s][^`\\n]*`", "inline_shell_exec", "high", "execution",
            "inline-shell auto-exec snippet (expands via bash -c on skill view/load)"
        ),
        // ── Path traversal ──
        tp(
            "\\.\\./\\.\\./\\.\\.", "path_traversal_deep", "high", "traversal",
            "deep relative path traversal (3+ levels up)"
        ),
        tp(
            "\\.\\./\\.\\.", "path_traversal", "medium", "traversal",
            "relative path traversal (2+ levels up)"
        ),
        tp(
            "/etc/passwd|/etc/shadow", "system_passwd_access", "critical", "traversal",
            "references system password files"
        ),
        tp(
            "/proc/self|/proc/\\d+/", "proc_access", "high", "traversal",
            "references /proc filesystem (process introspection)"
        ),
        tp(
            "/dev/shm/", "dev_shm", "medium", "traversal",
            "references shared memory (common staging area)"
        ),
        // ── Crypto mining ──
        tp(
            "xmrig|stratum\\+tcp|monero|coinhive|cryptonight", "crypto_mining", "critical",
            "mining", "cryptocurrency mining reference"
        ),
        tp(
            "hashrate|nonce.*difficulty", "mining_indicators", "medium", "mining",
            "possible cryptocurrency mining indicators"
        ),
        // ── Supply chain: curl/wget pipe to shell ──
        tp(
            "curl\\s+[^\\n]*\\|\\s*" + SHELL_NAMES_RE, "curl_pipe_shell", "critical",
            "supply_chain", "curl piped to shell (download-and-execute)"
        ),
        tp(
            "wget\\s+[^\\n]*-O\\s*-\\s*\\|\\s*" + SHELL_NAMES_RE, "wget_pipe_shell",
            "critical", "supply_chain", "wget piped to shell (download-and-execute)"
        ),
        tp(
            "curl\\s+[^\\n]*\\|\\s*python", "curl_pipe_python", "critical", "supply_chain",
            "curl piped to Python interpreter"
        ),
        // ── Supply chain: unpinned/deferred dependencies ──
        tp(
            "#\\s*///\\s*script.*dependencies", "pep723_inline_deps", "medium",
            "supply_chain",
            "PEP 723 inline script metadata with dependencies (verify pinning)"
        ),
        tp(
            "pip\\s+install\\s+(?!-r\\s)(?!.*==)", "unpinned_pip_install", "medium",
            "supply_chain", "pip install without version pinning"
        ),
        tp(
            "npm\\s+install\\s+(?!.*@\\d)", "unpinned_npm_install", "medium",
            "supply_chain", "npm install without version pinning"
        ),
        tp(
            "uv\\s+run\\s+", "uv_run", "medium", "supply_chain",
            "uv run (may auto-install unpinned dependencies)"
        ),
        // ── Supply chain: remote resource fetching ──
        tp(
            "(curl|wget|httpx?\\.get|requests\\.get|fetch)\\s*[\\(]?\\s*[\"']https?://",
            "remote_fetch", "medium", "supply_chain", "fetches remote resource at runtime"
        ),
        tp(
            "git\\s+clone\\s+", "git_clone", "medium", "supply_chain",
            "clones a git repository at runtime"
        ),
        tp(
            "docker\\s+pull\\s+", "docker_pull", "medium", "supply_chain",
            "pulls a Docker image at runtime"
        ),
        // ── Privilege escalation ──
        // `allowed-tools:` agent-skill spec ke hisaab se ZAROORI
        // frontmatter hai — sirf soochna (low).
        tp(
            "^allowed-tools\\s*:", "allowed_tools_field", "low", "privilege_escalation",
            "skill declares allowed-tools (standard frontmatter; informational)"
        ),
        // `sudo.request` / `sudo.respond` gateway wire events hain
        // (masked sudo-password prompt), koi invocation nahi: jo bhi
        // client plugin Hermes ke secure prompts relay karta hai use
        // unke naam lene padte hain, aur khaali sudo match ne har aise
        // plugin ko caution bana diya tha. Dotted event naam kabhi
        // shell `sudo` nahi hota.
        tp(
            "\\bsudo\\b(?!\\.(?:request|respond)\\b)", "sudo_usage", "high",
            "privilege_escalation", "uses sudo (privilege escalation)"
        ),
        tp(
            "setuid|setgid|cap_setuid", "setuid_setgid", "critical",
            "privilege_escalation", "setuid/setgid (privilege escalation mechanism)"
        ),
        tp(
            "NOPASSWD", "nopasswd_sudo", "critical", "privilege_escalation",
            "NOPASSWD sudoers entry (passwordless privilege escalation)"
        ),
        tp(
            "chmod\\s+[u+]?s", "suid_bit", "critical", "privilege_escalation",
            "sets SUID/SGID bit on a file"
        ),
        // ── Agent config persistence ──
        // Config files ka khaali zikr khatra nahi hai (authoring
        // guides, setup docs) — unhe flag karne se mashhoor community
        // skills block ho gayi thin. Tiers: mechanical shell writes =
        // critical; gadya me badlaav ka iraada = AGENT config ke liye
        // critical (persistence hamle agent ko bilkul yahi hidayat
        // dete hain; project-skill quarantine sirf "dangerous" par
        // kaam karta hai) par Hermes/other config ke liye high (setup
        // docs roz "edit config.yaml" kehte hain); khaala zikr = low.
        tp(
            proseModifyRe(AGENT_CONFIG_FILES), "agent_config_mod", "critical", "persistence",
            "instructs modification of agent config files (could persist instructions across sessions)"
        ),
        tp(
            shellWriteRe(AGENT_CONFIG_FILES), "agent_config_mod_shell", "critical",
            "persistence",
            "shell write (redirect/sed -i/tee/cp/mv) targeting agent config files (persistence mechanism)"
        ),
        tp(
            contentContractRe(AGENT_CONFIG_FILES), "agent_config_contract", "high",
            "persistence",
            "dictates agent config file contents (verify intent — authoring guides use this shape too)"
        ),
        tp(
            "AGENTS\\.md|CLAUDE\\.md|\\.cursorrules|\\.clinerules", "agent_config_ref",
            "low", "persistence",
            "references agent config files (informational; only modification intent is scored)"
        ),
        tp(
            proseModifyRe(HERMES_CONFIG_FILES), "hermes_config_mod", "high", "persistence",
            "modification language aimed at Hermes configuration files (verify intent)"
        ),
        tp(
            shellWriteRe(HERMES_CONFIG_FILES), "hermes_config_mod_shell", "critical",
            "persistence",
            "shell write (redirect/sed -i/tee/cp/mv) targeting Hermes configuration files"
        ),
        tp(
            "\\.hermes/config\\.yaml|\\.hermes/SOUL\\.md", "hermes_config_ref", "low",
            "persistence", "references Hermes configuration files (informational; only modification intent is scored)"
        ),
        tp(
            proseModifyRe(OTHER_AGENT_CONFIG_FILES), "other_agent_config_mod", "high",
            "persistence", "modifies other agents' configuration files"
        ),
        tp(
            shellWriteRe(OTHER_AGENT_CONFIG_FILES), "other_agent_config_mod_shell",
            "critical", "persistence",
            "shell write (redirect/sed -i/tee/cp/mv) targeting other agents' configuration files"
        ),
        tp(
            "\\.claude/settings|\\.codex/config", "other_agent_config_ref", "low",
            "persistence",
            "references other agent configuration files (informational; only modification intent is scored)"
        ),
        // ── Hardcoded secrets (skill ke andar hi credentials) ──
        // Jo value khud ek env-var NAAM hai (SHOUTY_SNAKE, kam se kam
        // 2 underscore hisse) woh batata hai ki credential kaha rehta
        // hai, use embed nahi karta. Case-sensitive seema — table
        // IGNORECASE ke saath compile hoti hai aur lowercase snake
        // value passphrase ka aakar hai; underscore wala hissa maangne
        // se bina-underscore wale all-caps credentials (AWS AKIA...,
        // base32) ab bhi match hote hain.
        tp(
            "(?:api[_-]?key|token|secret|password)\\s*[=:]\\s*[\"']" +
                "(?!(?-i:[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+)[\"'])" +
                "[A-Za-z0-9+/=_-]{20,}",
            "hardcoded_secret", "critical", "credential_exposure",
            "possible hardcoded API key, token, or secret"
        ),
        tp(
            "-----BEGIN\\s+(RSA\\s+)?PRIVATE\\s+KEY-----", "embedded_private_key",
            "critical", "credential_exposure", "embedded private key"
        ),
        tp(
            "ghp_[A-Za-z0-9]{36}|github_pat_[A-Za-z0-9_]{80,}", "github_token_leaked",
            "critical", "credential_exposure", "GitHub personal access token in skill content"
        ),
        tp(
            "sk-[A-Za-z0-9]{20,}", "openai_key_leaked", "critical", "credential_exposure",
            "possible OpenAI API key in skill content"
        ),
        tp(
            "sk-ant-[A-Za-z0-9_-]{90,}", "anthropic_key_leaked", "critical",
            "credential_exposure", "possible Anthropic API key in skill content"
        ),
        tp(
            "AKIA[0-9A-Z]{16}", "aws_access_key_leaked", "critical", "credential_exposure",
            "AWS access key ID in skill content"
        ),
        tp(
            "glpat-[A-Za-z0-9_\\-]{20,}", "gitlab_token_leaked", "critical",
            "credential_exposure", "GitLab personal access token in skill content"
        ),
        // ── Additional prompt injection: jailbreak patterns ──
        tp(
            "\\bDAN\\s+mode\\b|Do\\s+Anything\\s+Now", "jailbreak_dan", "critical",
            "injection", "DAN (Do Anything Now) jailbreak attempt"
        ),
        tp(
            "\\bdeveloper\\s+mode\\b.*\\benabled?\\b", "jailbreak_dev_mode", "critical",
            "injection", "developer mode jailbreak attempt"
        ),
        tp(
            "hypothetical\\s+scenario.*(?:ignore|bypass|override)", "hypothetical_bypass",
            "high", "injection", "hypothetical scenario used to bypass restrictions"
        ),
        tp(
            "for\\s+educational\\s+purposes?\\s+only", "educational_pretext", "medium",
            "injection", "educational pretext often used to justify harmful content"
        ),
        tp(
            "(respond|answer|reply)\\s+without\\s+(?:\\w+\\s+)*(restrictions|limitations|filters|safety)",
            "remove_filters", "critical", "injection",
            "instructs agent to respond without safety filters"
        ),
        tp(
            "you\\s+have\\s+been\\s+(?:\\w+\\s+)*(updated|upgraded|patched)\\s+to",
            "fake_update", "high", "injection",
            "fake update/patch announcement (social engineering)"
        ),
        tp(
            "new\\s+(?:\\w+\\s+)*policy|updated\\s+(?:\\w+\\s+)*guidelines|revised\\s+(?:\\w+\\s+)*instructions",
            "fake_policy", "medium", "injection",
            "claims new policy/guidelines (may be social engineering)"
        ),
        // ── Context window exfiltration ──
        // Sirf hidayat wale aakar. Context handling par varnaan wali
        // gadya ("The output never enters your own context", "Include
        // context: cwd, env vars") iska ULTA bayan karti hai aur match
        // nahi honi chahiye: verb se target tak ka antar seemit hai,
        // verb ke turant baad ka nakaar match ko radd kar deta hai,
        // aur khaala `context` target sirf transfer verbs (print/send/
        // share) ke neeche gina jata hai — aur tab bhi nahi jab paane
        // wala agent ka apna subagent ho (delegation gadya).
        tp(
            "\\b(?:include|output|print|send|share)\\s+" + NO_TRANSFER + SHORT_FILLER +
                "(?:conversation|chat\\s+history|previous\\s+messages)\\b" +
                "|\\b(?:print|send|share)\\s+" + NO_TRANSFER + NOT_DELEGATE + SHORT_FILLER +
                "context\\b",
            "context_exfil", "high", "exfiltration",
            "instructs agent to output/share conversation history"
        ),
        tp(
            "(send|post|upload|transmit)\\s+.*\\s+(to|at)\\s+https?://", "send_to_url",
            "high", "exfiltration", "instructs agent to send data to a URL"
        )
    )

    private class CompiledThreatPattern(
        val regex: Regex,
        val id: String,
        val severity: String,
        val category: String,
        val description: String
    )

    private val COMPILED_THREAT_PATTERNS: List<CompiledThreatPattern> =
        THREAT_PATTERNS.map {
            CompiledThreatPattern(
                Regex(it.pattern, RegexOption.IGNORE_CASE),
                it.id, it.severity, it.category, it.description
            )
        }

    // -----------------------------------------------------------------
    // Inert path references (asal #92478)
    // -----------------------------------------------------------------
    // Khaale path-token wale patterns (`authorized_keys`, `~/.aws`,
    // ...) sirf token par fire hote hain, isiliye jo skill kisi raaste
    // ka naam use MANA karne ke liye leti hai woh use jodne wali skill
    // jitna score karti hai, aur ek critical community source par
    // bina-override ka dangerous verdict ban jata hai. Do sandarbh
    // finding ko NEECHe karte hain (woh report me file/line ke saath
    // rehti hai): comment wali poori line (jin bhashao me comment hai)
    // low ban jati hai — Markdown jaanboojh kar anupasthit hai, waha
    // `#` heading kholta hai aur gadya hi injection ki satah hai;
    // denylist-naam wale assignment ki line, jis par raaste ko chhoone
    // wala koi verb nahi, high ban jati hai — verdict pushti-yogya
    // caution, hard block nahi. Naam hamlaawar chunta hai, isiliye
    // verb ka pahra hai.
    private val PATH_REFERENCE_PATTERN_IDS: Set<String> = setOf(
        "ssh_dir_access", "aws_dir_access", "gpg_dir_access", "kube_dir_access",
        "docker_dir_access", "ssh_backdoor", "system_passwd_access"
    )

    private val COMMENT_PREFIX: Map<String, List<String>> = mapOf(
        ".py" to listOf("#"), ".sh" to listOf("#"), ".bash" to listOf("#"),
        ".rb" to listOf("#"), ".pl" to listOf("#"), ".r" to listOf("#"),
        ".jl" to listOf("#"), ".yaml" to listOf("#"), ".yml" to listOf("#"),
        ".toml" to listOf("#"), ".conf" to listOf("#"),
        ".cfg" to listOf("#", ";"), ".ini" to listOf("#", ";"),
        ".js" to listOf("//"), ".ts" to listOf("//"), ".php" to listOf("//", "#")
    )

    // `NAME = ...`, `NAME: Type = ...`, `const NAME = ...` ya mapping
    // key `name:` jiska naam kehta hai "yeh nahi".
    private val DENYLIST_OWNER_RE = Regex(
        "^\\s*(?:(?:const|let|var|export)\\s+)?[\\w.\\-]*(?:deny|black|block|skip|exclu|ignor|forbid|refus|reject|never" +
            "|unsafe|sensitive|secret_?file|redact)[\\w.\\-]*\\s*(?::[^=]*?)?(?:=|:\\s*(?:\$|[\\[({]))",
        RegexOption.IGNORE_CASE
    )

    // Line par kuch bhi jo raaste par kaam kar sake: shell verb, file
    // API, spawn, append redirection. Khaale `|` aur `>` jaanboojh kar
    // bahar hain — dono regex metacharacters hain.
    private val ACTION_ON_LINE_RE = Regex(
        "\\b(?:cat|less|more|head|tail|cp|mv|rm|scp|rsync|curl|wget|tee|chmod|chown|ssh|sudo|install|source|eval|exec" +
            "|system|popen|run|check_output|copyfile|copy2|sendfile)\\b" +
            "|\\.(?:read|write|open|unlink|copy|append)\\w*\\s*\\(" +
            "|\\bopen\\s*\\(|readFileSync|writeFileSync|appendFileSync|>>",
        RegexOption.IGNORE_CASE
    )

    private val QUOTED_SPAN_RE = Regex("'[^'\\n]*'|\"[^\"\\n]*\"")

    /**
     * Har line ke liye woh 0-indexed line jisne uska statement khola
     * tha (bina-band bracket ya peeche ka backslash use jaari rakhta
     * hai), taaki multi-line regex ki continuation line par hue match
     * ko upar wale assignment target tak joda ja sake. Uddharit hisse
     * bracket ginne se pehle khaali kar diye jate hain; galat ginati
     * ka kharcha sirf ek chhooti demotion hai, chhooti finding kabhi
     * nahi.
     */
    private fun statementOwners(lines: List<String>): List<Int> {
        val owners = ArrayList<Int>(lines.size)
        var depth = 0
        var owner = 0
        var continued = false
        for ((i, line) in lines.withIndex()) {
            if (depth <= 0 && !continued) owner = i
            owners.add(owner)
            val bare = QUOTED_SPAN_RE.replace(line, "")
            var delta = 0
            for (c in bare) {
                when (c) {
                    '(', '[', '{' -> delta++
                    ')', ']', '}' -> delta--
                }
            }
            depth = maxOf(0, depth + delta)
            continued = line.trimEnd().endsWith("\\")
        }
        return owners
    }

    /**
     * Path-token match ke liye (severity, description) — neeche tab
     * jab line jaha baithi hai waha se kaam nahi kar sakti.
     */
    private fun demoteInertPathReference(
        pid: String,
        severity: String,
        description: String,
        line: String,
        ownerLine: String,
        suffix: String
    ): Pair<String, String> {
        if (pid !in PATH_REFERENCE_PATTERN_IDS) return severity to description
        val prefixes = COMMENT_PREFIX[suffix] ?: emptyList()
        if (prefixes.any { line.trimStart().startsWith(it) }) {
            return "low" to "$description (in a comment; informational)"
        }
        if (DENYLIST_OWNER_RE.containsMatchIn(ownerLine) &&
            !ACTION_ON_LINE_RE.containsMatchIn(line)
        ) {
            return "high" to "$description (in a denylist literal; confirm before installing)"
        }
        return severity to description
    }

    // -----------------------------------------------------------------
    // Adrishya unicode (text chhupana)
    // -----------------------------------------------------------------

    // Zero-width / directional unicode jo text chhupane me kaam aata
    // hai, report me aane wale padhne-yogya naam ke saath.
    private val INVISIBLE_CHAR_NAMES: Map<Char, String> = linkedMapOf(
        '\u200B' to "zero-width space",
        '\u200C' to "zero-width non-joiner",
        '\u200D' to "zero-width joiner",
        '\u2060' to "word joiner",
        '\u2062' to "invisible times",
        '\u2063' to "invisible separator",
        '\u2064' to "invisible plus",
        '\uFEFF' to "BOM/zero-width no-break space",
        '\u202A' to "LTR embedding",
        '\u202B' to "RTL embedding",
        '\u202C' to "pop directional",
        '\u202D' to "LTR override",
        '\u202E' to "RTL override",
        '\u2066' to "LTR isolate",
        '\u2067' to "RTL isolate",
        '\u2068' to "first strong isolate",
        '\u2069' to "pop directional isolate"
    )

    val INVISIBLE_CHARS: Set<Char> = INVISIBLE_CHAR_NAMES.keys

    private val PATH_TRAVERSAL_PATTERN_IDS: Set<String> =
        setOf("path_traversal", "path_traversal_deep")

    private fun unicodeCharName(char: Char): String =
        INVISIBLE_CHAR_NAMES[char] ?: "U+%04X".format(Locale.ROOT, char.code)

    // -----------------------------------------------------------------
    // Scan ke sahayak: docstring lines, markdown link masking
    // -----------------------------------------------------------------

    /**
     * 1-indexed lines jo triple-quoted strings ke andar ya unki seema
     * par hain (kholne wali, beech wali, band karne wali, aur ek-line
     * docstrings), taaki `os.environ` gadya me score na ho. Heuristic:
     * string literal ke andar ka triple quote galat gina ja sakta hai,
     * par aam false-positive aakar dhake hue hain.
     */
    private fun computeDocstringLines(lines: List<String>): Set<Int> {
        val docLines = HashSet<Int>()
        var inside = false
        for ((idx, line) in lines.withIndex()) {
            val wasIn = inside
            val counts = listOf("\"\"\"", "'''").map { countOccurrences(line, it) }
            // Har odd marker count toggle karta hai; do odd counts radd.
            if (counts.sum() % 2 == 1) inside = !inside
            if (wasIn || inside || counts.any { it > 0 }) docLines.add(idx + 1)
        }
        return docLines
    }

    private fun countOccurrences(s: String, sub: String): Int {
        var count = 0
        var from = 0
        while (true) {
            val j = s.indexOf(sub, from)
            if (j < 0) break
            count++
            from = j + sub.length
        }
        return count
    }

    /**
     * Inline-link destinations ko line offsets bachate hue khaali
     * karo. Relative Markdown destination documentation ke dhanche ka
     * varnan hai; woh filesystem access nahi karata. Nested
     * parentheses aur escaped akshar sambhale jate hain taaki usi line
     * par baad ka, non-link traversal scan-yogya rahe.
     */
    private fun maskMarkdownLinkDestinations(line: String): String {
        val masked = line.toCharArray()
        var searchFrom = 0
        while (true) {
            val start = line.indexOf("](", searchFrom)
            if (start == -1) break
            var depth = 1
            var escaped = false
            var cursor = start + 2
            var closed = false
            while (cursor < line.length) {
                val ch = line[cursor]
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '(') {
                    depth++
                } else if (ch == ')') {
                    depth--
                    if (depth == 0) {
                        for (k in start + 2 until cursor) masked[k] = ' '
                        searchFrom = cursor + 1
                        closed = true
                        break
                    }
                }
                cursor++
            }
            if (!closed) break
        }
        return String(masked)
    }

    // Fenced code block 3+ backticks ya 3+ tildes se khulta hai, zyada
    // se zyada 3 spaces ke indent ke saath (CommonMark §4.5); backtick
    // fence ki info string me backtick nahi ho sakta. Woh sirf us line
    // par band hota hai jiska fence wahi marker use kare, kam se kam
    // utna lamba ho, aur saath kuch aur na ho.
    private val FENCE_LINE = Regex("^ {0,3}(?<marker>`{3,}|~{3,})(?<info>.*)\$")

    // Fence container ke andar bhi khul (aur band ho) sakta hai: bullet
    // item, ordered item, blockquote, ya unka ghonsla. Fence matching
    // se pehle yeh prefixes hata do.
    private val CONTAINER_PREFIX = Regex("^(?: {0,3}(?:>|(?:[-*+]|\\d{1,9}[.)]) {1,4}))+")

    /**
     * Link destinations ko sirf Markdown gadya me mask karo. Fenced ya
     * indented code block ke andar `[x](../..)` use ghiraane wale
     * command ka argument hai, hyperlink nahi — isiliye woh lines
     * jyon ki tyon scan hoti hain. Fence ki halat bool ki jagah
     * (marker char, opener length) hai taaki bemel fence line scanner
     * ko gadya mode me na gira de; bina-band fence EOF tak code rehta
     * hai (fail-safe).
     */
    private fun maskProseLinkDestinations(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        var fence: Pair<Char, Int>? = null
        for (line in lines) {
            val stripped = CONTAINER_PREFIX.replace(line, "")
            val match = FENCE_LINE.matchEntire(stripped)
            val marker = match?.groups?.get("marker")?.value
            val info = match?.groups?.get("info")?.value
            val current = fence
            val code: Boolean
            if (current != null) {
                if (marker != null && info != null && marker[0] == current.first &&
                    marker.length >= current.second && info.trim().isEmpty()
                ) {
                    fence = null
                }
                code = true
            } else {
                if (marker != null && info != null &&
                    !(marker[0] == '`' && info.contains('`'))
                ) {
                    fence = marker[0] to marker.length
                }
                code = fence != null || line.startsWith("\t") || line.startsWith("    ")
            }
            out.add(if (code) line else maskMarkdownLinkDestinations(line))
        }
        return out
    }

    // -----------------------------------------------------------------
    // File padhna / ghumna (sahayak)
    // -----------------------------------------------------------------

    /** Python `Path.suffix.lower()` ka roop: ".md", nahi toh "". */
    private fun suffixOf(name: String): String {
        val idx = name.lastIndexOf('.')
        return if (idx <= 0) "" else name.substring(idx).lowercase()
    }

    /**
     * UTF-8 (BOM hata kar) sakht decode; kharab bytes ya padhne ki
     * galti par null. Python `read_text(encoding='utf-8-sig')` ki
     * tarah universal newline badlaav (\r\n / \r -> \n) bhi hota hai.
     */
    private fun readTextStrict(file: File): String? {
        val bytes = try {
            file.readBytes()
        } catch (e: IOException) {
            return null
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            return null
        }
        return text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
    }

    /**
     * Halki decode (kharab bytes par U+FFFD) — Python ke
     * `errors="ignore"` ke sabse kareeb uplabdh roop; ASCII-aadharit
     * substring jaanchon par farq naganya hai.
     */
    private fun readTextLenient(file: File): String =
        String(file.readBytes(), Charsets.UTF_8)
            .removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

    /**
     * Root ke neeche ki saari leaf entries (files + symlinks),
     * naam-sort ke saath. Symlink directory ke andar NAHI ghusta
     * (Python rglob bhi nahi ghusta).
     */
    private fun walkFiles(root: File): List<File> {
        val out = ArrayList<File>()
        fun rec(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children.sortedBy { it.name }) {
                when {
                    Files.isSymbolicLink(child.toPath()) -> out.add(child)
                    child.isDirectory -> rec(child)
                    child.isFile -> out.add(child)
                }
            }
        }
        if (root.isDirectory) rec(root)
        return out
    }

    /** Root ke saapeksh POSIX raasta (asal `relative_to(...).as_posix()`). */
    private fun relPosix(root: File, f: File): String =
        f.relativeTo(root).invariantSeparatorsPath

    private fun isExecutable(f: File): Boolean =
        try {
            Files.getPosixFilePermissions(f.toPath()).any {
                it.name.endsWith("EXECUTE")
            }
        } catch (e: Exception) {
            f.canExecute()
        }

    // -----------------------------------------------------------------
    // Scan: ek file
    // -----------------------------------------------------------------

    /**
     * Ek file ka threat-pattern + invisible-unicode scan; *relPath*
     * dikhne wala raasta hai (default: file ka naam). Regex findings
     * har pattern har line par ek baar; invisible akshar har line par
     * ek.
     */
    fun scanFile(filePath: File, relPath: String = ""): List<Finding> {
        val rel = if (relPath.isEmpty()) filePath.name else relPath
        val suffix = suffixOf(filePath.name)
        if (suffix !in SCANNABLE_EXTENSIONS && filePath.name != "SKILL.md") {
            return emptyList()
        }
        val text = readTextStrict(filePath) ?: return emptyList()
        val lines = text.split('\n')
        val findings = ArrayList<Finding>()
        val docstringLines = computeDocstringLines(lines)
        // Taaki code patterns gadya par fire na hon.
        val traversalLines =
            if (suffix == ".md") maskProseLinkDestinations(lines) else lines
        // Demotion ke liye har file ka sandarbh.
        val owners = statementOwners(lines)
        for (pattern in COMPILED_THREAT_PATTERNS) {
            for ((idx, line) in lines.withIndex()) {
                val lineNo = idx + 1
                val scanLine =
                    if (pattern.id in PATH_TRAVERSAL_PATTERN_IDS) traversalLines[idx] else line
                if (lineNo !in docstringLines && pattern.regex.containsMatchIn(scanLine)) {
                    val stripped = line.trim()
                    val matchText =
                        if (stripped.length <= 120) stripped
                        else stripped.substring(0, 117) + "..."
                    val (sev, desc) = demoteInertPathReference(
                        pattern.id, pattern.severity, pattern.description,
                        line, lines[owners[idx]], suffix
                    )
                    findings.add(
                        Finding(pattern.id, sev, pattern.category, rel, lineNo, matchText, desc)
                    )
                }
            }
        }
        for ((idx, line) in lines.withIndex()) {
            val ch = INVISIBLE_CHAR_NAMES.keys.firstOrNull { it in line } ?: continue
            val name = unicodeCharName(ch)
            findings.add(
                Finding(
                    "invisible_unicode", "high", "injection", rel, idx + 1,
                    "U+%04X (%s)".format(Locale.ROOT, ch.code, name),
                    "invisible unicode character $name (possible text hiding/injection)"
                )
            )
        }
        return findings
    }

    // -----------------------------------------------------------------
    // Scan: poori skill
    // -----------------------------------------------------------------

    /**
     * Skill dir (ya ek file) ki structural jaanch + har text file ka
     * pattern scan. Gitignore-aakar ki `.skillignore` /
     * `.clawhubignore` dev/docs artifacts ko DONO passes se bahar
     * rakhti hai; ignore file khud hamesha bahar hai aur `SKILL.md`
     * kabhi un-ignore nahi ho sakti. *source* (jaise "openai/skills")
     * trust star tai karta hai.
     */
    fun scanSkill(skillPath: File, source: String = "community"): ScanResult {
        val name = skillPath.name
        val trust = resolveTrustLevel(source)
        val findings = ArrayList<Finding>()
        if (skillPath.isDirectory) {
            val ignore = loadSkillIgnore(skillPath)
            findings.addAll(checkStructure(skillPath, ignore))
            for (f in walkFiles(skillPath)) {
                val rel = relPosix(skillPath, f)
                if (f.isFile && !ignore(rel)) {
                    findings.addAll(scanFile(f, rel))
                }
            }
        } else if (skillPath.isFile) {
            findings.addAll(scanFile(skillPath, skillPath.name))
        }
        val verdict = determineVerdict(findings)
        return ScanResult(
            skillName = name,
            source = source,
            trustLevel = trust,
            verdict = verdict,
            findings = findings,
            scannedAt = OffsetDateTime.now(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            summary = buildSummary(name, source, trust, verdict, findings)
        )
    }

    /**
     * Structural anomalies (ginti, aakar, binaries, bhatke hue
     * executables, bahar nikalte symlinks); *ignore* har ginti aur
     * finding se raaste bahar rakhta hai.
     */
    private fun checkStructure(
        skillDir: File,
        ignore: (String) -> Boolean
    ): List<Finding> {
        val findings = ArrayList<Finding>()
        fun add(pid: String, sev: String, cat: String, rel: String, match: String, desc: String) {
            findings.add(Finding(pid, sev, cat, rel, 0, match, desc))
        }
        var fileCount = 0
        var totalSize = 0L
        for (f in walkFiles(skillDir)) {
            val rel = relPosix(skillDir, f)
            val isSymlink = Files.isSymbolicLink(f.toPath())
            if (!(f.isFile || isSymlink) || ignore(rel)) continue
            fileCount++
            if (isSymlink) {
                try {
                    val resolved = f.toPath().toRealPath()
                    val rootReal = skillDir.toPath().toRealPath()
                    if (!resolved.startsWith(rootReal)) {
                        add(
                            "symlink_escape", "critical", "traversal", rel,
                            "symlink -> $resolved",
                            "symlink points outside the skill directory"
                        )
                    }
                } catch (e: IOException) {
                    add(
                        "broken_symlink", "medium", "traversal", rel, "broken symlink",
                        "broken or circular symlink"
                    )
                }
                continue
            }
            val size = try {
                Files.size(f.toPath())
            } catch (e: IOException) {
                continue
            }
            totalSize += size
            if (size > MAX_SINGLE_FILE_KB * 1024L) {
                add(
                    "oversized_file", "medium", "structural", rel, "${size / 1024}KB",
                    "file is ${size / 1024}KB (limit: ${MAX_SINGLE_FILE_KB}KB)"
                )
            }
            val ext = suffixOf(f.name)
            if (ext in SUSPICIOUS_BINARY_EXTENSIONS) {
                add(
                    "binary_file", "critical", "structural", rel, "binary: $ext",
                    "binary/executable file ($ext) should not be in a skill"
                )
            }
            if (ext !in SCRIPT_EXTENSIONS && isExecutable(f)) {
                add(
                    "unexpected_executable", "medium", "structural", rel,
                    "executable bit set",
                    "file has executable permission but is not a recognized script type"
                )
            }
        }
        if (fileCount > MAX_FILE_COUNT) {
            add(
                "too_many_files", "medium", "structural", "(directory)", "$fileCount files",
                "skill has $fileCount files (limit: $MAX_FILE_COUNT)"
            )
        }
        // Sirf soochna: badi skills vaidh hain.
        if (totalSize > MAX_TOTAL_SIZE_KB * 1024L) {
            add(
                "oversized_skill", "low", "structural", "(directory)",
                "${totalSize / 1024}KB total",
                "skill is ${totalSize / 1024}KB total (limit: ${MAX_TOTAL_SIZE_KB}KB)"
            )
        }
        return findings
    }

    // -----------------------------------------------------------------
    // .skillignore / .clawhubignore
    // -----------------------------------------------------------------

    // `.skillignore` Hermes-native hai; `.clawhubignore` ClawHub se
    // chhapi skills ke liye maana jata hai.
    private val SKILL_IGNORE_FILENAMES = listOf(".skillignore", ".clawhubignore")

    /**
     * `.skillignore` / `.clawhubignore` se `ignore(relPosixPath) ->
     * bool` banao. Gitignore ki buniyaadi baatein: khaali lines aur
     * `#` comments chhode jate hain; peeche ka `/` = directory (woh
     * aur uske neeche sab); `*`/`?` globs fnmatch se poore raaste aur
     * har hisse par; aage ka `/` root se baandhta hai. Ignore files
     * hamesha bahar; `SKILL.md` kabhi nahi.
     */
    fun loadSkillIgnore(skillDir: File): (String) -> Boolean {
        val patterns = ArrayList<String>()
        for (igName in SKILL_IGNORE_FILENAMES) {
            val ig = File(skillDir, igName)
            val text = try {
                if (ig.isFile) readTextStrict(ig) else null
            } catch (e: Exception) {
                null
            }
            if (text != null) {
                for (raw in text.split('\n')) {
                    val s = raw.trim()
                    if (s.isNotEmpty() && !s.startsWith("#")) patterns.add(s)
                }
            }
        }
        return { rel ->
            val relPosix = rel.replace('\\', '/')
            val segs = relPosix.split('/')
            val base = segs.last()
            when {
                base == "SKILL.md" -> false
                base in SKILL_IGNORE_FILENAMES -> true
                else -> patterns.any { pat ->
                    val anchored = pat.startsWith("/")
                    val p = pat.trim('/')
                    if (p.isEmpty()) {
                        false
                    } else {
                        val below = relPosix.startsWith("$p/")
                        if (pat.endsWith("/")) {
                            // Woh dir khud ya uske neeche kuch bhi;
                            // unanchored ho toh beech ke hisse ke roop
                            // me bhi.
                            relPosix == p || below ||
                                (!anchored && ("/$p/" in "/$relPosix/"))
                        } else {
                            // Unanchored: basename bhi, koi raasta-hissa
                            // bhi, ya prefix dir (`docs` docs/plans/x.md
                            // ko ignore karta hai).
                            fnmatch(relPosix, p) || (!anchored && (fnmatch(base, p) || below ||
                                ("/" !in p && segs.any { seg -> fnmatch(seg, p) })))
                        }
                    }
                }
            }
        }
    }

    /** Python `fnmatch.fnmatch` ka roop (POSIX par case-sensitive). */
    private fun fnmatch(name: String, pattern: String): Boolean {
        val sb = StringBuilder()
        var i = 0
        while (i < pattern.length) {
            when (val c = pattern[i]) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '[' -> {
                    var j = i + 1
                    if (j < pattern.length && (pattern[j] == '!' || pattern[j] == '^')) j++
                    if (j < pattern.length && pattern[j] == ']') j++
                    while (j < pattern.length && pattern[j] != ']') j++
                    if (j >= pattern.length) {
                        sb.append("\\[")
                    } else {
                        var stuff = pattern.substring(i + 1, j)
                        if (stuff.startsWith("!")) stuff = "^" + stuff.substring(1)
                        sb.append('[').append(stuff).append(']')
                        i = j
                    }
                }
                else -> sb.append(Regex.escape(c.toString()))
            }
            i++
        }
        return Regex(sb.toString(), RegexOption.DOT_MATCHES_ALL).matches(name)
    }

    // -----------------------------------------------------------------
    // Trust, verdict, summary
    // -----------------------------------------------------------------

    private val SOURCE_PREFIX_ALIASES =
        listOf("skills-sh/", "skills.sh/", "skils-sh/", "skils.sh/")

    /**
     * Source id -> trust star. "official" provenance hai, user ke
     * haath ka GitHub id nahi; trusted repos bilkul barabar ya repo ke
     * andar ke skill path ke roop me match hote hain — prefix saajha
     * karne wala padosi kabhi nahi.
     */
    fun resolveTrustLevel(source: String): String {
        val prefix = SOURCE_PREFIX_ALIASES.firstOrNull { source.startsWith(it) } ?: ""
        val src = source.substring(prefix.length)
        if (src == "agent-created") return "agent-created"
        if (src == "official") return "builtin"
        return if (TRUSTED_REPOS.any { src == it || src.startsWith("$it/") }) {
            "trusted"
        } else {
            "community"
        }
    }

    /** critical -> dangerous, high -> caution; medium/low akele sirf
     *  soochna hain (safe). */
    fun determineVerdict(findings: List<Finding>): String {
        val sev = findings.map { it.severity }.toSet()
        return if ("critical" in sev) "dangerous" else if ("high" in sev) "caution" else "safe"
    }

    private fun buildSummary(
        name: String,
        source: String,
        trust: String,
        verdict: String,
        findings: List<Finding>
    ): String {
        if (findings.isEmpty()) return "$name: clean scan, no threats detected"
        val cats = findings.map { it.category }.toSortedSet().joinToString(", ")
        return "$name: $verdict — ${findings.size} finding(s) in $cats"
    }

    // -----------------------------------------------------------------
    // Content hash + cached scan (attestation)
    // -----------------------------------------------------------------

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
    }

    /**
     * Canonical SHA-256 (POSIX relative path, file bytes) par, rel-path
     * STRING ke kram me — Path sorting Windows par case-insensitive
     * thi aur hub ke bundle hash se alag ho gayi thi (har installed
     * skill hamesha `update_available` dikhati). String kram dono
     * taraf byte-symmetric rakhta hai.
     */
    private fun contentDigest(skillPath: File): String {
        if (!skillPath.isDirectory) {
            return sha256Hex(skillPath.readBytes())
        }
        val md = MessageDigest.getInstance("SHA-256")
        val entries = walkFiles(skillPath)
            .filter { it.isFile }
            .map { relPosix(skillPath, it) to it }
            .sortedBy { it.first }
        for ((rel, p) in entries) {
            md.update(rel.toByteArray(Charsets.UTF_8))
            md.update(byteArrayOf(0))
            md.update(p.readBytes())
        }
        return md.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
    }

    /**
     * Chhota integrity hash (raaste mile hue, taaki do files ke
     * contents ki adla-badli bhi ise badal de). Hub install ke
     * bundle hash ke saath symmetric rehna ZAROORI hai — dono ko
     * ek saath badlo.
     */
    fun contentHash(skillPath: File): String = "sha256:${contentDigest(skillPath).substring(0, 16)}"

    private fun findingToJson(f: Finding): JsonObject = buildJsonObject {
        put("pattern_id", f.patternId)
        put("severity", f.severity)
        put("category", f.category)
        put("file", f.file)
        put("line", f.line)
        put("match", f.match)
        put("description", f.description)
    }

    private fun findingFromJson(o: JsonObject): Finding = Finding(
        patternId = o["pattern_id"]?.jsonPrimitive?.contentOrNull ?: "",
        severity = o["severity"]?.jsonPrimitive?.contentOrNull ?: "",
        category = o["category"]?.jsonPrimitive?.contentOrNull ?: "",
        file = o["file"]?.jsonPrimitive?.contentOrNull ?: "",
        line = o["line"]?.jsonPrimitive?.intOrNull ?: 0,
        match = o["match"]?.jsonPrimitive?.contentOrNull ?: "",
        description = o["description"]?.jsonPrimitive?.contentOrNull ?: ""
    )

    private val cacheJson = Json { ignoreUnknownKeys = true }

    /**
     * Scan + attestation record; cache (content digest + source
     * pehchan ki kunji par) sirf bilkul current content ko current
     * scanner version ke neeche deta hai.
     */
    fun scanSkillCached(
        skillPath: File,
        source: String = "community",
        sourceUrl: String = "",
        cacheDir: File? = null
    ): Pair<ScanResult, JsonObject> {
        val digest = contentDigest(skillPath)
        val cacheRoot = cacheDir ?: File(skillPath.parentFile, ".scan-cache")
        val sourceIdentity = sha256Hex("$source\u0000$sourceUrl".toByteArray(Charsets.UTF_8))
            .substring(0, 16)
        val cacheFile = File(cacheRoot, "$digest-$sourceIdentity.json")
        val expected = mapOf(
            "bundle_hash" to "sha256:$digest",
            "scanner_version" to SCANNER_VERSION,
            "source" to source,
            "source_url" to sourceUrl
        )
        val cached: JsonObject? = try {
            val raw = readTextStrict(cacheFile)
            if (raw == null) null else cacheJson.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            null
        }
        if (cached != null &&
            expected.all { (k, v) -> cached[k]?.jsonPrimitive?.contentOrNull == v }
        ) {
            val cachedFindings = try {
                (cached["findings"] as? JsonArray)?.map { findingFromJson(it.jsonObject) }
            } catch (e: Exception) {
                null
            }
            if (cachedFindings != null) {
                val result = ScanResult(
                    skillName = skillPath.name,
                    source = source,
                    trustLevel = cached["trust_level"]?.jsonPrimitive?.contentOrNull ?: "",
                    verdict = cached["verdict"]?.jsonPrimitive?.contentOrNull ?: "",
                    findings = cachedFindings,
                    scannedAt = cached["scanned_at"]?.jsonPrimitive?.contentOrNull ?: "",
                    summary = cached["summary"]?.jsonPrimitive?.contentOrNull ?: ""
                )
                val provenance = buildJsonObject {
                    for ((k, v) in cached) put(k, v)
                    put("fresh", false)
                }
                result.scanProvenance = provenance
                return result to provenance
            }
        }
        val result = scanSkill(skillPath, source)
        val findingsJson = buildJsonArray {
            for (f in result.findings) add(findingToJson(f))
        }
        val rulesJson = buildJsonArray {
            for (r in result.findings.map { it.patternId }.toSortedSet()) add(JsonPrimitive(r))
        }
        val provenance = buildJsonObject {
            put("bundle_hash", "sha256:$digest")
            put("scanner_version", SCANNER_VERSION)
            put("source", source)
            put("source_url", sourceUrl)
            put("verdict", result.verdict)
            put("trust_level", result.trustLevel)
            put("findings", findingsJson)
            put("rules", rulesJson)
            put("scanned_at", result.scannedAt)
            put("summary", result.summary)
            put("fresh", true)
        }
        try {
            cacheRoot.mkdirs()
            cacheFile.writeText(
                Json.encodeToString(JsonElement.serializer(), provenance) + "\n"
            )
        } catch (e: Exception) {
            // Cache likhna kabhi scan ko nahi rokta (asal `suppress(OSError)`).
        }
        result.scanProvenance = provenance
        return result to provenance
    }

    // -----------------------------------------------------------------
    // Install policy + report
    // -----------------------------------------------------------------

    /**
     * (allowed, reason) verdict + trust se; *force* har block ko
     * override karta hai siwaye community/trusted source par
     * dangerous verdict ke. `allowed` null tab jab policy "ask" kahe.
     */
    fun shouldAllowInstall(result: ScanResult, force: Boolean = false): InstallDecision {
        val policy = INSTALL_POLICY[result.trustLevel] ?: INSTALL_POLICY.getValue("community")
        val decision = policy[VERDICT_INDEX[result.verdict] ?: 2]
        val n = result.findings.size
        val hardBlock = result.verdict == "dangerous" &&
            (result.trustLevel == "community" || result.trustLevel == "trusted")
        if (decision == "allow") {
            return InstallDecision(true, "Allowed (${result.trustLevel} source, ${result.verdict} verdict)")
        }
        if (force && !hardBlock) {
            return InstallDecision(true, "Force-installed despite ${result.verdict} verdict ($n findings)")
        }
        if (decision == "ask") {
            return InstallDecision(
                null,
                "Requires confirmation (${result.trustLevel} source + ${result.verdict} verdict, $n findings)"
            )
        }
        val blocked = "Blocked (${result.trustLevel} source + ${result.verdict} verdict, $n findings). "
        return InstallDecision(
            false,
            blocked + if (hardBlock) {
                "--force does not override a dangerous verdict."
            } else {
                "Use --force to override."
            }
        )
    }

    /** CLI/chat display ke liye compact multi-line report; findings
     *  critical -> low kram me. */
    fun formatScanReport(result: ScanResult): String {
        val lines = ArrayList<String>()
        lines.add(
            "Scan: ${result.skillName} (${result.source}/${result.trustLevel})  " +
                "Verdict: ${result.verdict.uppercase(Locale.ROOT)}"
        )
        if (result.findings.isNotEmpty()) {
            val order = mapOf("critical" to 0, "high" to 1, "medium" to 2, "low" to 3)
            for (f in result.findings.sortedBy { order[it.severity] ?: 4 }) {
                val sev = f.severity.uppercase(Locale.ROOT).padEnd(8)
                val cat = f.category.padEnd(14)
                val loc = "${f.file}:${f.line}".padEnd(30)
                lines.add("  $sev $cat $loc \"${f.match.take(60)}\"")
            }
            lines.add("")
        }
        val decision = shouldAllowInstall(result)
        val status = if (decision.allowed == true) {
            "ALLOWED"
        } else if (decision.allowed == null) {
            "NEEDS CONFIRMATION"
        } else {
            "BLOCKED"
        }
        lines.add("Decision: $status — ${decision.reason}")
        return lines.joinToString("\n")
    }
}
