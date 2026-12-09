package com.hermes.agent.memory

import android.util.Log
import com.hermes.agent.providers.CacheControlDto
import com.hermes.agent.providers.ChatMessageDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Egress redaction — PARITY_LIST §3.
 *
 * Asal roop: `agent/redact.py` ka scrub engine (`redact_sensitive_text` /
 * `redact_for_egress`) + `agent/memory_manager.py` ka sanitize hissa
 * (`sanitize_context`, `_redact_for_provider`, `_redact_messages_for_egress`,
 * `StreamingContextScrubber`, `build_memory_context_block`).
 *
 * Seema (asal jaisi): jo bhi memory fan-out se bahari memory provider ki
 * taraf jata hai — turn sync, recall query, memory-tool mirror, provider
 * tool args — woh pehle yahi se scrub hota hai, kyunki providers jo
 * milta hai use archive kar lete hain (#115104). Built-in store ki
 * LOCAL likhai (memory tool → file) isse NAHI guzarti — asal me bhi
 * sirf bahar jaane wala roop scrub hota hai. Manager ke fan-out points
 * ([MemoryManager.syncTurn], [MemoryManager.notifyMemoryWrite],
 * on_turn_start) aur provider tool adapters yahi ek component istemal
 * karte hain — koi dusri copy nahi.
 *
 * Pakke niyam (asal se):
 * - Egress scrub hamesha ON hai (`force=True` roop): `security.
 *   redact_secrets` wali setting sirf local logs ki hai, bahar jaane
 *   wale data ki nahi. [secretsRedactionEnabled] sirf [redactSensitiveText]
 *   ke bina-force roop ko band kar sakta hai.
 * - Scrub fail ho toh FAIL CLOSED: [REDACTION_UNAVAILABLE] lautta hai,
 *   kachcha text kabhi nahi.
 * - Web-URL query params aur `user:pass@` userinfo jaan-bujh kar
 *   passthrough hain (OAuth callback / magic link na tootein) — sirf
 *   DB connection-string password aur colon-less bare-token userinfo
 *   mask hote hain. Yeh asal ka documented faisla hai (#34029).
 */
object EgressRedaction {

    /** Fail-closed sentinel — asal REDACTION_UNAVAILABLE. */
    const val REDACTION_UNAVAILABLE: String = "[redaction-unavailable]"

    private const val TAG = "EgressRedaction"

    /**
     * `security.redact_secrets` ka Android pull — sirf bina-force
     * [redactSensitiveText] ke liye. Default ON (asal secure default);
     * egress ([redactForEgress]) ise hamesha override karta hai.
     * §4 config system aane par yahi se config se jud sakta hai.
     */
    @Volatile
    var secretsRedactionEnabled: Boolean = true

    // ------------------------------------------------------------------
    // Mask sahayak (asal mask_secret / _mask_token)
    // ------------------------------------------------------------------

    /** Display control characters — masked secret kabhi multiline/invisible bytes na de. */
    private val DISPLAY_CONTROL_RE = Regex(
        "[\u0000-\u001F\u007F\u0080-\u009F\u200B-\u200F\u202A-\u202E\u2060-\u2064]"
    )

    /**
     * Display mask — asal `mask_secret`: control bytes pehle saaf;
     * [floor] se chhota → [placeholder]; warna `head...tail` roop.
     */
    fun maskSecret(
        value: String,
        head: Int = 4,
        tail: Int = 4,
        floor: Int = 12,
        placeholder: String = "***",
        empty: String = ""
    ): String {
        val cleaned = if (value.isEmpty()) value else DISPLAY_CONTROL_RE.replace(value, "")
        if (cleaned.isEmpty()) return empty
        return if (cleaned.length < floor) {
            placeholder
        } else {
            cleaned.substring(0, head) + "..." + cleaned.substring(cleaned.length - tail)
        }
    }

    /** Log token mask — asal `_mask_token` (18-char floor, 6 prefix / 4 suffix). */
    fun maskToken(token: String): String =
        if (token.isEmpty()) "***" else maskSecret(token, head = 6, tail = 4, floor = 18)

    /**
     * Non-reusable sentinel mask — asal `_mask_token_nonreusable`:
     * sirf vendor prefix label, koi head/tail char nahi, taaki koi
     * agent kata-hua mask wapas config me likh kar asli credential
     * ko dead string na bana de (#35519). File-read roop ke liye;
     * egress roop [maskToken] istemal karta hai.
     */
    fun maskTokenNonreusable(token: String): String {
        val label = if (token.isEmpty()) {
            ""
        } else {
            prefixSubstrings.firstOrNull { token.startsWith(it) } ?: ""
        }
        return if (label.isNotEmpty()) "«redacted:$label…»" else "«redacted-secret»"
    }

    // ------------------------------------------------------------------
    // Vault-value registry (asal redact.py ka vault hissa)
    // ------------------------------------------------------------------
    // Browser vault fill se guzre asal secret values generic regex se
    // nahi pakde jate, isliye fill path exact bytes yaha register karta
    // hai aur har egress scrub unhe pehle kaat-ta hai — preference se
    // upar, hamesha. Android app single-profile hai, isliye asal ki
    // profile-scoped bucket yaha ek hi hai. Sirf memory me rehta hai:
    // kabhi persist/log nahi hota. Bounded (64) — purane pehle nikalte.

    private const val VAULT_MAX_VALUES = 64
    private val vaultLock = Any()
    private val vaultValues = LinkedHashMap<String, Unit>()

    /** Ek exact vault secret value register karo (fill se PEHLE bulana hai). */
    fun registerVaultRedactionValue(value: String?) {
        if (value.isNullOrEmpty()) return
        val normalized = value.replace("\r", "").replace("\n", "")
        synchronized(vaultLock) {
            for (v in listOf(value, normalized)) {
                if (v.isNotEmpty()) {
                    vaultValues.remove(v) // dobara register = recency taaza
                    vaultValues[v] = Unit
                }
            }
            while (vaultValues.size > VAULT_MAX_VALUES) {
                vaultValues.remove(vaultValues.keys.first())
            }
        }
    }

    /** Register kiye saare values bhool jao (profile teardown / lock). */
    fun clearVaultRedactionValues() {
        synchronized(vaultLock) { vaultValues.clear() }
    }

    /** Har registered vault value ka exact-substring scrub (sabse lamba pehle). */
    fun redactRegisteredVaultValues(text: String): String {
        if (text.isEmpty()) return text
        val values = synchronized(vaultLock) {
            vaultValues.keys.sortedByDescending { it.length }
        }
        var out = text
        for (v in values) {
            if (v in out) out = out.replace(v, "«redacted-vault-secret»")
        }
        return out
    }

    // ------------------------------------------------------------------
    // Prefix patterns (asal _PREFIX_PATTERNS) + plugin registry
    // ------------------------------------------------------------------
    // Har pattern ek literal prefix se shuru hota hai — pre-screen gate
    // (_PREFIX_SUBSTRINGS) inhi literals se banta hai, taaki gate kabhi
    // false-negative na ho. Plugin patterns ADDITIVE-ONLY hain: ek
    // plugin sirf mask badha sakta hai, kam kabhi nahi.

    private val BUILTIN_PREFIX_PATTERNS: List<String> = listOf(
        "sk-[A-Za-z0-9_-](?:\\.?[A-Za-z0-9_-]){9,}",
        "ghp_[A-Za-z0-9]{10,}",            // GitHub PAT (classic)
        "github_pat_[A-Za-z0-9_]{10,}",    // GitHub PAT (fine-grained)
        "gho_[A-Za-z0-9]{10,}",            // GitHub OAuth access token
        "ghu_[A-Za-z0-9]{10,}",            // GitHub user-to-server token
        "ghs_[A-Za-z0-9]{10,}",            // GitHub server-to-server token
        "ghr_[A-Za-z0-9]{10,}",            // GitHub refresh token
        "xapp-\\d+-[A-Za-z0-9-]{10,}",     // Slack app-level token
        "xox[baprs]-[A-Za-z0-9-]{10,}",    // Slack bot/app/user tokens
        "AIza[A-Za-z0-9_-]{30,}",          // Google API keys
        "pplx-[A-Za-z0-9]{10,}",           // Perplexity
        "fal_[A-Za-z0-9_-]{10,}",          // Fal.ai
        "fc-[A-Za-z0-9]{10,}",             // Firecrawl
        "bb_live_[A-Za-z0-9_-]{10,}",      // BrowserBase
        "gAAAA[A-Za-z0-9_=-]{20,}",        // Codex encrypted tokens
        "AKIA[A-Z0-9]{16}",                // AWS Access Key ID
        "sk_live_[A-Za-z0-9]{10,}",        // Stripe secret key (live)
        "sk_test_[A-Za-z0-9]{10,}",        // Stripe secret key (test)
        "rk_live_[A-Za-z0-9]{10,}",        // Stripe restricted key
        "SG\\.[A-Za-z0-9_-]{10,}",         // SendGrid API key
        "hf_[A-Za-z0-9]{10,}",             // HuggingFace token
        "r8_[A-Za-z0-9]{10,}",             // Replicate API token
        "npm_[A-Za-z0-9]{10,}",            // npm access token
        "pypi-[A-Za-z0-9_-]{10,}",         // PyPI API token
        "dop_v1_[A-Za-z0-9]{10,}",         // DigitalOcean PAT
        "doo_v1_[A-Za-z0-9]{10,}",         // DigitalOcean OAuth
        "am_(?:org_)?[A-Za-z0-9]{20,}",    // AgentMail API key
        "sk_[A-Za-z0-9_]{10,}",            // ElevenLabs TTS key
        "tvly-[A-Za-z0-9]{10,}",           // Tavily search API key
        "exa_[A-Za-z0-9]{10,}",            // Exa search API key
        "gsk_[A-Za-z0-9]{10,}",            // Groq Cloud API key
        "syt_[A-Za-z0-9]{10,}",            // Matrix access token
        "retaindb_[A-Za-z0-9]{10,}",       // RetainDB API key
        "hsk-[A-Za-z0-9]{10,}",            // Hindsight API key
        "mem0_[A-Za-z0-9]{10,}",           // Mem0 Platform API key
        "brv_[A-Za-z0-9]{10,}",            // ByteRover API key
        "xai-[A-Za-z0-9]{30,}",            // xAI (Grok) API key
        "ntn_[A-Za-z0-9]{10,}",            // Notion internal integration token
        "fw-[A-Za-z0-9]{30,}",             // Fireworks AI API key
        "fw_[A-Za-z0-9]{30,}",             // Fireworks AI API key
        "fpk_[A-Za-z0-9]{30,}",            // Fireworks AI project key
        "glpat-[A-Za-z0-9_\\-]{10,}",      // GitLab personal access token
        "gloas-[A-Za-z0-9_\\-]{10,}",      // GitLab OAuth application secret
        "gldt-[A-Za-z0-9_\\-]{10,}",       // GitLab deploy token
        "glrt-[A-Za-z0-9_.\\-]{10,}",      // GitLab runner authentication token
        "glrtr-[A-Za-z0-9_.\\-]{10,}",     // GitLab runner registration token
        "glcbt-[A-Za-z0-9_\\-]{10,}",      // GitLab CI/CD job token
        "glptt-[A-Za-z0-9_\\-]{10,}",      // GitLab pipeline trigger token
        "glft-[A-Za-z0-9_\\-]{10,}",       // GitLab feed token
        "glimt-[A-Za-z0-9_\\-]{10,}",      // GitLab incoming mail token
        "glagent-[A-Za-z0-9_\\-]{10,}",    // GitLab agent (KAS) token
        "glsoat-[A-Za-z0-9_\\-]{10,}",     // GitLab service-account access token
        "glffct-[A-Za-z0-9_\\-]{10,}",     // GitLab feature-flags client token
        "glwt-[A-Za-z0-9_\\-]{10,}",       // GitLab workspace token
        "GR1348941[A-Za-z0-9_\\-]{10,}",   // GitLab legacy runner registration token
        "pk-lf-[A-Za-z0-9\\-]{8,}"         // Langfuse public key
    )

    private val pluginPatterns = LinkedHashMap<String, MutableList<String>>()
    private val registryLock = Any()

    @Volatile
    private var prefixRegex: Regex = compilePrefixMatcher(BUILTIN_PREFIX_PATTERNS)

    @Volatile
    private var prefixSubstrings: List<String> =
        BUILTIN_PREFIX_PATTERNS.map { extractLiteralPrefix(it) }

    private fun compilePrefixMatcher(patterns: List<String>): Regex =
        Regex("(?<![A-Za-z0-9_-])(" + patterns.joinToString("|") + ")(?![A-Za-z0-9_-])")

    /** Regex ke shuru ke literal chars (pehle metachar tak) — asal `_extract_literal_prefix`. */
    private fun extractLiteralPrefix(pattern: String): String {
        val meta = "[(\\.?*+|{^\$"
        for (i in pattern.indices) {
            if (pattern[i] in meta) return pattern.substring(0, i)
        }
        return pattern
    }

    private fun hasKnownPrefixSubstring(text: String): Boolean =
        prefixSubstrings.any { it in text }

    private fun rebuildPrefixMatcher() {
        val combined = BUILTIN_PREFIX_PATTERNS + pluginPatterns.values.flatten()
        prefixRegex = compilePrefixMatcher(combined)
        prefixSubstrings = combined.map { extractLiteralPrefix(it) }
    }

    /**
     * Plugin ke redaction patterns additively register karo; kubool
     * hue patterns ki ginati lautti hai (asal `register_redaction_patterns`).
     * Kharab entries (na compile hone wale, top-level alternation,
     * nested unbounded quantifier, 2 se kam literal prefix chars) aur
     * duplicates chetaavni ke saath chhod diye jate hain — kabhi
     * raise nahi hota, taaki ek toota plugin startup na tode.
     */
    fun registerRedactionPatterns(patterns: List<String>?, source: String = "plugin"): Int {
        val accepted = mutableListOf<String>()
        for (raw in patterns ?: emptyList()) {
            val pattern = raw.trim()
            if (pattern.isEmpty()) {
                Log.w(TAG, "$source: skipping empty/non-string redaction pattern")
                continue
            }
            try {
                Regex(pattern)
            } catch (e: Exception) {
                Log.w(TAG, "$source: skipping invalid redaction pattern $pattern (${e.message})")
                continue
            }
            val rejected = when {
                hasTopLevelAlternation(pattern) ->
                    "$source: skipping redaction pattern $pattern — top-level alternation escapes " +
                        "the literal-prefix guarantee; wrap alternation in a group after the prefix"
                hasNestedUnboundedRepeat(pattern) ->
                    "$source: skipping redaction pattern $pattern — nested unbounded quantifiers " +
                        "can backtrack catastrophically"
                extractLiteralPrefix(pattern).length < 2 ->
                    "$source: skipping redaction pattern $pattern — must start with at least 2 " +
                        "literal characters (needed for the pre-screen substring gate)"
                else -> null
            }
            if (rejected != null) {
                Log.w(TAG, rejected)
                continue
            }
            val existing = synchronized(registryLock) { pluginPatterns.values.flatten() }
            if (pattern in BUILTIN_PREFIX_PATTERNS || pattern in existing || pattern in accepted) {
                continue
            }
            accepted += pattern
        }
        if (accepted.isNotEmpty()) {
            synchronized(registryLock) {
                pluginPatterns.getOrPut(source) { mutableListOf() }.addAll(accepted)
                rebuildPrefixMatcher()
            }
            Log.i(TAG, "$source: registered ${accepted.size} redaction pattern(s)")
        }
        return accepted.size
    }

    /** Saare plugin patterns gira do (sirf tests/teardown ke liye — asal `_reset_plugin_redaction_patterns`). */
    fun resetPluginRedactionPatterns() {
        synchronized(registryLock) {
            pluginPatterns.clear()
            rebuildPrefixMatcher()
        }
    }

    // -- Plugin pattern structural jaanch (asal _pattern_structure) ------
    // Top-level `|` literal-prefix guarantee ko todta hai; group ke
    // andar unbounded repeat par group ke bahar unbounded quantifier
    // (``(a+)+``) canonical ReDoS shakal hai. Sirf structural jaanch
    // hai; overlapping branches pakde nahi jate.

    private fun skipCharClass(pattern: String, start: Int): Int {
        var i = start
        i += if (pattern.getOrNull(i + 1) == ']') 2 else 1 // aage wala ']' literal hai
        while (i < pattern.length && pattern[i] != ']') {
            i += if (pattern[i] == '\\') 2 else 1
        }
        return i
    }

    private fun unboundedQuantifierFollows(pattern: String, j: Int): Boolean {
        if (j >= pattern.length) return false
        if (pattern[j] == '*' || pattern[j] == '+') return true
        if (pattern[j] == '{') {
            val k = pattern.indexOf('}', j)
            val body = if (k != -1) pattern.substring(j + 1, k) else ""
            val head = body.dropLast(1)
            return head.isNotEmpty() && head.all { it.isDigit() } && body.endsWith(",")
        }
        return false
    }

    /** Ek scan → (top-level alternation hai?, nested unbounded repeat hai?) */
    private fun patternStructure(pattern: String): Pair<Boolean, Boolean> {
        var topLevelAlt = false
        var nested = false
        val containsUnbounded = mutableListOf(false) // per open group
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            when {
                ch == '\\' -> {
                    i += 2
                    continue
                }
                ch == '[' -> i = skipCharClass(pattern, i)
                ch == '(' -> containsUnbounded.add(false)
                ch == ')' -> {
                    val inner = if (containsUnbounded.size > 1) {
                        containsUnbounded.removeAt(containsUnbounded.lastIndex)
                    } else {
                        false
                    }
                    if (inner && unboundedQuantifierFollows(pattern, i + 1)) nested = true
                    containsUnbounded[containsUnbounded.lastIndex] =
                        containsUnbounded[containsUnbounded.lastIndex] || inner
                }
                ch == '|' && containsUnbounded.size == 1 -> topLevelAlt = true
                unboundedQuantifierFollows(pattern, i) -> {
                    containsUnbounded[containsUnbounded.lastIndex] = true
                    if (ch == '{') {
                        val close = pattern.indexOf('}', i)
                        if (close != -1) i = close
                    }
                }
            }
            i += 1
        }
        return Pair(topLevelAlt, nested)
    }

    private fun hasTopLevelAlternation(pattern: String): Boolean = patternStructure(pattern).first

    private fun hasNestedUnboundedRepeat(pattern: String): Boolean = patternStructure(pattern).second

    // ------------------------------------------------------------------
    // Assignment / header / URL patterns (asal redact.py)
    // ------------------------------------------------------------------

    /** Query-string ke woh param naam jinke values hamesha raaz hain (asal _SENSITIVE_QUERY_PARAMS). */
    private val SENSITIVE_QUERY_PARAMS: Set<String> = setOf(
        "access_token", "refresh_token", "id_token", "token", "api_key", "apikey",
        "client_secret", "password", "auth", "jwt", "session", "secret", "key",
        "code", "signature", "x-amz-signature", "x-goog-signature", "sig"
    )

    private const val SECRET_ENV_NAMES =
        "(?:API_?KEY|KEY|TOKEN|SECRET|PASSWORD|PASSWD|PASS|PW|CREDENTIAL|AUTH)"

    /** Uppercase ENV assignment — asal _ENV_ASSIGN_RE (koi IGNORECASE nahi). */
    private val ENV_ASSIGN_RE = Regex(
        "([A-Z0-9_]{0,50}" + SECRET_ENV_NAMES + "[A-Z0-9_]{0,50})\\s*=\\s*(['\"]?)(\\S+)\\2"
    )

    /** Lowercase env naam — sirf underscore-boundary roop (asal _ENV_ASSIGN_LOWER_RE). */
    private val ENV_ASSIGN_LOWER_RE = Regex(
        "(?<![a-z0-9_])([a-z0-9_]+(?:_|^)(?:key|pass|pw|token|secret|password|passwd|credential|auth)" +
            "(?=[^a-z0-9_]|\$))\\s*=\\s*(['\"]?)(\\S+)\\2",
        RegexOption.IGNORE_CASE
    )

    private const val SECRET_CFG_NAMES =
        "(?:api[ _.\\-]?key|token|secret|passwd|password|credential|auth)"
    private const val LINE_NUMBER_GUTTER = "(?:[0-9]+(?:[|:\\-]|\\t)[ \\t]*)?"
    private const val CFG_VALUE = "(['\"]?)([^\\s&]+?)\\2(?=[\\s&]|\$)"

    /** Config keyword ka sasta pre-gate (asal _CFG_SECRET_WORD_RE). */
    private val CFG_SECRET_WORD_RE = Regex(SECRET_CFG_NAMES, RegexOption.IGNORE_CASE)

    /** Namespaced (dotted) config key — asal _CFG_DOTTED_RE. */
    private val CFG_DOTTED_RE = Regex(
        "(?<![A-Za-z0-9_.\\-])([A-Za-z0-9_\\-]++\\.[A-Za-z0-9_.\\-]*" + SECRET_CFG_NAMES +
            "[A-Za-z0-9_.\\-]*+|[A-Za-z0-9_.\\-]*" + SECRET_CFG_NAMES +
            "[A-Za-z0-9_.\\-]*\\.[A-Za-z0-9_\\-]++)=" + CFG_VALUE,
        RegexOption.IGNORE_CASE
    )

    /** Line-start bare config key (gutter ke peeche bhi) — asal _CFG_ANCHORED_RE. */
    private val CFG_ANCHORED_RE = Regex(
        "(^[ \\t]*" + LINE_NUMBER_GUTTER + "(?:export[ \\t]+)?[A-Za-z0-9_\\-]*" + SECRET_CFG_NAMES +
            "[A-Za-z0-9_\\-]*)=" + CFG_VALUE,
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )

    private const val YAML_CFG_NAMES =
        "(?:api[ _.\\-]?key|token|secret|passwd|password|credential)"

    /** Unquoted YAML colon assignment — asal _YAML_ASSIGN_RE (bare `auth` isme nahi). */
    private val YAML_ASSIGN_RE = Regex(
        "(^[ \\t]*+" + LINE_NUMBER_GUTTER + "[A-Za-z0-9_.\\-]*" + YAML_CFG_NAMES +
            "[A-Za-z0-9_.\\-]*+)(:[ \\t]*+)(?!['\"])([^\\s&]++)",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )

    private const val JSON_KEY_NAMES =
        "(?:api_?[Kk]ey|token|secret|password|access_token|refresh_token|auth_token|bearer|" +
            "secret_value|raw_secret|secret_input|key_material)"

    /** JSON field — asal _JSON_FIELD_RE. */
    private val JSON_FIELD_RE = Regex(
        "(\"" + JSON_KEY_NAMES + "\")\\s*:\\s*\"([^\"]+)\"",
        RegexOption.IGNORE_CASE
    )

    /** JSON-encoded string ke andar wahi field (escape depth barabar) — asal _JSON_FIELD_ESCAPED_RE. */
    private val JSON_FIELD_ESCAPED_RE = Regex(
        "((\\\\+)\"" + JSON_KEY_NAMES + "\\2\")\\s*:\\s*\\2\"([^\"\\\\]+)\\2\"",
        RegexOption.IGNORE_CASE
    )

    /** Python repr mapping field — asal _PYTHON_REPR_FIELD_RE (groups: key, sep, s-prefix, s-value, d-prefix, d-value). */
    private val PYTHON_REPR_FIELD_RE = Regex(
        "'([A-Za-z_][A-Za-z0-9_]*)'(\\s*:\\s*)" +
            "(?:([bB]?)'((?:\\\\.|[^'\\\\])+)'|([bB]?)\"((?:\\\\.|[^\"\\\\])+)\")"
    )

    private val PYTHON_REPR_SECRET_KEYS: Set<String> = setOf(
        "access_token", "refresh_token", "id_token", "auth_token", "token",
        "api_key", "apikey", "client_secret", "secret", "password", "passwd",
        "private_key", "credential", "credentials", "authorization", "bearer",
        "secret_value", "raw_secret", "secret_input", "key_material"
    )
    private val PYTHON_REPR_ENV_SUFFIXES: List<String> = listOf(
        "_API_KEY", "_TOKEN", "_SECRET", "_PASSWORD", "_PASSWD", "_CREDENTIAL", "_CREDENTIALS"
    )
    private val PYTHON_REPR_CREDENTIAL_SUFFIXES: List<String> = listOf(
        "apikey", "api_key", "token", "secret", "password", "passwd", "credential", "credentials"
    )

    /** Authorization / Proxy-Authorization header — asal _AUTH_HEADER_RE. */
    private val AUTH_HEADER_RE = Regex(
        "((?:Proxy-)?Authorization:\\s*)([A-Za-z][\\w.+-]*\\s+)?([^\\s\"']+)",
        RegexOption.IGNORE_CASE
    )

    /** API-key style headers — asal _SECRET_HEADER_RE. */
    private val SECRET_HEADER_RE = Regex(
        "((?:x-api-key|x-goog-api-key|api-key|apikey|x-api-token|x-auth-token|x-access-token)" +
            "\\s*:\\s*)(\\S+)",
        RegexOption.IGNORE_CASE
    )

    /** Telegram bot token — asal _TELEGRAM_RE. */
    private val TELEGRAM_RE = Regex("(?<!\\d)(bot)?(\\d{8,}):([-A-Za-z0-9_]{30,})")

    /** PEM private key block — asal _PRIVATE_KEY_RE. */
    private val PRIVATE_KEY_RE =
        Regex("-----BEGIN[A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END[A-Z ]*PRIVATE KEY-----")

    /** DB connection string ka password — asal _DB_CONNSTR_RE. */
    private val DB_CONNSTR_RE = Regex(
        "((?:postgres(?:ql)?|mysql|mongodb(?:\\+srv)?|redis|amqp)://[^:\\s]+:)([^@\\s]+)(@)",
        RegexOption.IGNORE_CASE
    )

    /** Bare-token URL userinfo (`scheme://TOKEN@host`) — asal _URL_BARE_TOKEN_RE. */
    private val URL_BARE_TOKEN_RE = Regex(
        "((?:https?|wss?|git|ssh|ftp|ftps|sftp)://)([^\\s:@/]{8,})(@[^\\s]+)",
        RegexOption.IGNORE_CASE
    )

    /** JWT — asal _JWT_RE. */
    private val JWT_RE = Regex("eyJ[A-Za-z0-9_-]{10,}(?:\\.[A-Za-z0-9_=-]{4,}){0,2}")

    /** Zhipu ka bina-prefix `id.secret` roop — asal _ZHIPU_API_KEY_RE. */
    private val ZHIPU_API_KEY_RE =
        Regex("(?<![A-Za-z0-9_.-])([0-9a-f]{32}\\.[A-Za-z0-9]{16,})(?![A-Za-z0-9_.-])")

    /** E.164 phone — asal _SIGNAL_PHONE_RE. */
    private val SIGNAL_PHONE_RE = Regex("(\\+[1-9]\\d{6,14})(?![A-Za-z0-9])")

    /** Poora text hi form body ho tabhi — asal _FORM_BODY_RE. */
    private val FORM_BODY_RE =
        Regex("^[A-Za-z_][A-Za-z0-9_.-]*=[^&\\s]*(?:&[A-Za-z_][A-Za-z0-9_.-]*=[^&\\s]*)+\$")

    /** Bearer residue sweep (sirf egress) — asal _BEARER_RESIDUE_RE. */
    private val BEARER_RESIDUE_RE = Regex(
        "\\bBearer\\s+(?:\\[[^\\]]+\\]|[A-Za-z0-9._~+/-]{20,}=*)",
        RegexOption.IGNORE_CASE
    )

    /** Token body ko todne wale control/zero-width chars — asal _CONTROL_CHARS_RE. */
    private val CONTROL_CHARS_RE = Regex(
        "[\u0000-\u001F\u007F\u200B-\u200F\u2028-\u202F\u2060\uFEFF]"
    )

    /** Control-split token ki span jaanch ke token-body chars — asal _TOKEN_BODY_CHARS. */
    private val TOKEN_BODY_CHARS: Set<Char> =
        (('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('_', '-', '.')).toSet()

    private fun isControlChar(c: Char): Boolean {
        val n = c.code
        return n in 0x00..0x1F || n == 0x7F || n in 0x200B..0x200F ||
            n in 0x2028..0x202F || n == 0x2060 || n == 0xFEFF
    }

    /** Programmatic env lookup value (`os.getenv(...)` aadi) secret nahi hai — asal _ENV_LOOKUP_VALUE_RE. */
    private val ENV_LOOKUP_VALUE_RE =
        Regex("^(?:os\\.(?:getenv|environ)|process\\.env|\\\$ENV\\{)")

    private const val SHELL_VAR_REF = "\\\$(?:\\{[A-Za-z_]\\w*[^}]*\\}|[A-Za-z_]\\w*)"

    /** Poora value hi $VAR / $(...) / ~/path / absolute path ho — asal _PATH_OR_VAR_VALUE_RE. */
    private val PATH_OR_VAR_VALUE_RE =
        Regex("^(?:" + SHELL_VAR_REF + "|\\\$\\(|~|/)(?:[\\w./:-]|" + SHELL_VAR_REF + ")*\$")

    /** Path segment jo asal me opaque secret lagta hai — asal _OPAQUE_PATH_SEGMENT_RE. */
    private val OPAQUE_PATH_SEGMENT_RE =
        Regex("(?=[^.]*[a-z])(?=[^.]*[A-Z])(?=[^.]*[0-9])[^.]{16,}")

    private val HEX_VALUE_RE = Regex("[A-Fa-f0-9]+")
    private val OPAQUE_VALUE_RE = Regex("[A-Za-z0-9_./+=-]+")

    // -- Word-boundary keyword jaanch (asal _KEY_KEYWORD_RE aadi) -------
    // Keyword sirf word boundary par ginna hai (key edge, non-letter ke
    // baad, ya camelCase transition par) — `Secretary:`/`tokenizer:`
    // jaise aam shabdon ke andar chhupa keyword NAHI ginna, warna
    // sahi content mangled hota hai. ALL-CAPS keys isse bahar hain
    // (regex khud embedded matching rakhta hai).

    private val KEY_KEYWORD_RE = Regex(
        "(?:api|auth|access|refresh|session|secret)[ _.\\\\-]?(?:key|token)" +
            "|token|secret|passwd|password|pass|pw|credential|auth|key",
        RegexOption.IGNORE_CASE
    )

    private val STRONG_KEY_KEYWORD_RE = Regex(
        "(?:api|auth|access|refresh|session|id|bearer)[ _.\\\\-]?(?:key|token)" +
            "|key[ _.\\\\-]?material|secret|passwd|password|pass|pw|credential|auth|bearer",
        RegexOption.IGNORE_CASE
    )

    private val PASSWORD_KEY_RE = Regex("passwd|password|pass|pw", RegexOption.IGNORE_CASE)

    /** Position `i` ek word ki shuruaat hai? (asal _is_word_start) */
    private fun isWordStart(s: String, i: Int): Boolean {
        if (i == 0) return true
        val prev = s[i - 1]
        val cur = s[i]
        if (!prev.isLetter() || (cur.isUpperCase() && prev.isLowerCase())) return true
        return cur.isUpperCase() && prev.isUpperCase() && i + 1 < s.length && s[i + 1].isLowerCase()
    }

    /** Position `j` (exclusive) ek word ka ant hai? Ek trailing plural `s` absorbed (asal _is_word_end). */
    private fun isWordEnd(s: String, j: Int, allowPlural: Boolean = true): Boolean {
        if (j >= s.length) return true
        val cur = s[j]
        if (!cur.isLetter() || (cur.isUpperCase() && s[j - 1].isLowerCase())) return true
        return allowPlural && (cur == 's' || cur == 'S') && isWordEnd(s, j + 1, allowPlural = false)
    }

    private fun hasWordBoundedKeyword(key: String, keywordRe: Regex): Boolean =
        keywordRe.findAll(key).any { m ->
            isWordStart(key, m.range.first) && isWordEnd(key, m.range.last + 1)
        }

    /** `API_KEY`/`DB_PW` ginne jayein, `KEYBOARD`/`secretary` nahi — asal _key_has_secret_keyword. */
    private fun keyHasSecretKeyword(key: String): Boolean =
        hasWordBoundedKeyword(key, KEY_KEYWORD_RE)

    /**
     * Ambiguous `token`/`key` values ke liye credential-jaisi shakal
     * ki jaanch (asal _looks_like_opaque_credential) — chhote technical
     * scalars (`CPU`, `local`) sirf key naam par mask na hon.
     */
    private fun looksLikeOpaqueCredential(value: String): Boolean {
        if (value == "***" || value.startsWith("«redacted:")) return true
        if (value.length >= 16 && HEX_VALUE_RE.matchEntire(value) != null) return true
        if (value.length >= 20 && OPAQUE_VALUE_RE.matchEntire(value) != null) return true
        if (value.length < 12) return false
        var classes = 0
        if (value.any { it in 'a'..'z' }) classes++
        if (value.any { it in 'A'..'Z' }) classes++
        if (value.any { it in '0'..'9' }) classes++
        return classes >= 2
    }

    /**
     * ENV / JSON / YAML assignment passes ka saajha darwaza — asal
     * `_should_redact_assignment`: env-lookup values aur pehle se
     * masked values chhodo; (mangne par) key me word-bounded keyword
     * chahiye; path/var reference sirf password-class key par mask
     * ho; aakhir me key pakka credential-bearing ho ya value opaque
     * dikhe tabhi mask karo.
     */
    private fun shouldRedactAssignment(key: String, value: String, checkKeyword: Boolean): Boolean {
        if (ENV_LOOKUP_VALUE_RE.containsMatchIn(value)) return false
        if (value == "***" || value.startsWith("«redacted")) return false
        if (checkKeyword && !keyHasSecretKeyword(key)) return false
        if (PATH_OR_VAR_VALUE_RE.containsMatchIn(value) &&
            !hasWordBoundedKeyword(key, PASSWORD_KEY_RE)
        ) {
            // $VAR pakka reference hai; bare /... ya ~... nahi — har
            // segment ko path jaisa dikhna chahiye, warna woh secret
            // hai jo path char se shuru hua hai.
            val hasOpaqueSegment = value.split('/').any { seg ->
                OPAQUE_PATH_SEGMENT_RE.matchEntire(seg) != null
            }
            if (value.startsWith("\$") || !hasOpaqueSegment) return false
        }
        return hasWordBoundedKeyword(key, STRONG_KEY_KEYWORD_RE) ||
            looksLikeOpaqueCredential(value)
    }

    /** Repr-field wali policy: is naam wala field credential rakhta hai? (asal _is_python_repr_secret_key) */
    private fun isPythonReprSecretKey(key: String): Boolean {
        val folded = key.lowercase()
        if (folded in PYTHON_REPR_SECRET_KEYS) return true
        val isUpper = key.any { it.isLetter() } && key == key.uppercase()
        if (isUpper && PYTHON_REPR_ENV_SUFFIXES.any { key.endsWith(it) }) return true
        return PYTHON_REPR_CREDENTIAL_SUFFIXES.any { folded.endsWith(it) }
    }

    /** Structured config ko field-naam se mask karne walon ke liye — asal `is_secret_field_name`. */
    fun isSecretFieldName(key: String): Boolean = isPythonReprSecretKey(key)

    // ------------------------------------------------------------------
    // Scrub passes (asal _redact_assignments aadi)
    // ------------------------------------------------------------------

    /** ENV/CFG passes ka render: `key=<quote><mask><quote>`; darwaza fail ho toh match vaise ka vaisa. */
    private fun envAssignmentSub(m: MatchResult): String {
        val key = m.groupValues[1]
        val quote = m.groupValues[2]
        val value = m.groupValues[3]
        if (!shouldRedactAssignment(key, value, checkKeyword = true)) return m.value
        return key + "=" + quote + maskToken(value) + quote
    }

    /** JSON field render (asal): spacing `: ` par normalize hota hai; keyword gate nahi. */
    private fun jsonFieldSub(m: MatchResult): String {
        val quotedKey = m.groupValues[1]
        val value = m.groupValues[2]
        if (!shouldRedactAssignment(quotedKey, value, checkKeyword = false)) return m.value
        return quotedKey + ": \"" + maskToken(value) + "\""
    }

    /** Escaped JSON field render — escape depth wahi rehti hai. */
    private fun jsonFieldEscapedSub(m: MatchResult): String {
        val keyPart = m.groupValues[1]
        val slashes = m.groupValues[2]
        val value = m.groupValues[3]
        if (!shouldRedactAssignment(keyPart, value, checkKeyword = false)) return m.value
        return keyPart + ": " + slashes + "\"" + maskToken(value) + slashes + "\""
    }

    /** YAML render: key + colon hissa vaise ka vaisa, sirf value mask. */
    private fun yamlAssignmentSub(m: MatchResult): String {
        val key = m.groupValues[1]
        val colon = m.groupValues[2]
        val value = m.groupValues[3]
        if (!shouldRedactAssignment(key, value, checkKeyword = true)) return m.value
        return key + colon + maskToken(value)
    }

    /**
     * Python mapping repr fields ka poora mask — asal
     * `_redact_python_repr_fields`. Head/tail NAHI rakhta: escaped
     * repr atoms slicing boundary paar karke unescaped quote chhod
     * sakte hain; poora `***` dono quote roopon me parseable hai.
     */
    private fun pythonReprFieldSub(m: MatchResult): String {
        val key = m.groupValues[1]
        if (!isPythonReprSecretKey(key)) return m.value
        val singleValue = m.groups[4]?.value
        val prefix: String
        val quote: String
        val value: String
        if (singleValue != null) {
            prefix = m.groupValues[3]
            quote = "'"
            value = singleValue
        } else {
            prefix = m.groupValues[5]
            quote = "\""
            value = m.groups[6]?.value ?: ""
        }
        if (ENV_LOOKUP_VALUE_RE.containsMatchIn(value)) return m.value
        if ("***" in value || value.startsWith("«redacted:")) return m.value
        return "'" + key + "'" + m.groupValues[2] + prefix + quote + "***" + quote
    }

    /**
     * ENV / config / JSON / YAML assignment passes (asal
     * `_redact_assignments`). Jo passes `token=`/`key=` URL params ko
     * bhi match kar sakte hain woh `://` wale text ko chhod dete hain
     * (web-URL query params jaan-bujh kar passthrough hain; DB
     * connection strings apne pass se phir bhi surakshit hain).
     */
    private fun redactAssignments(text: String): String {
        var out = text
        if ('=' in out) {
            out = ENV_ASSIGN_RE.replace(out) { m -> envAssignmentSub(m) }
            if ("://" !in out) {
                // Lowercase naam URL params ko bhi match kar sakte
                // hain — isliye URL wale text par nahi.
                out = ENV_ASSIGN_LOWER_RE.replace(out) { m -> envAssignmentSub(m) }
            }
            // Keyword pre-gate pakka hai aur zaroori bhi: bina secret
            // keyword ke CFG passes match hi nahi kar sakte.
            if ("://" !in out && CFG_SECRET_WORD_RE.containsMatchIn(out)) {
                out = CFG_DOTTED_RE.replace(out) { m -> envAssignmentSub(m) }
                out = CFG_ANCHORED_RE.replace(out) { m -> envAssignmentSub(m) }
            }
        }
        if (':' in out && '"' in out) {
            out = JSON_FIELD_RE.replace(out) { m -> jsonFieldSub(m) }
            if ("\\\"" in out) {
                out = JSON_FIELD_ESCAPED_RE.replace(out) { m -> jsonFieldEscapedSub(m) }
            }
        }
        // Python mapping repr ({'API_KEY': '…'}): single-quoted, JSON
        // wala niyam use kabhi nahi dekhta.
        if (':' in out && '\'' in out) {
            out = PYTHON_REPR_FIELD_RE.replace(out) { m -> pythonReprFieldSub(m) }
        }
        // YAML aakhir me: quoted values JSON pass ke paas hain.
        if (':' in out && "://" !in out) {
            out = YAML_ASSIGN_RE.replace(out) { m -> yamlAssignmentSub(m) }
        }
        return out
    }

    /** DB connection-string password + bare-token URL userinfo (asal _redact_url_credentials). */
    private fun redactUrlCredentials(text: String): String {
        var out = DB_CONNSTR_RE.replace(text) { m ->
            m.groupValues[1] + "***" + m.groupValues[3]
        }
        out = URL_BARE_TOKEN_RE.replace(out) { m ->
            m.groupValues[1] + maskToken(m.groupValues[2]) + m.groupValues[3]
        }
        return out
    }

    /** Sensitive query params ke values `***` — asal _redact_query_string. */
    private fun redactQueryString(query: String): String {
        if (query.isEmpty()) return query
        return query.split('&').joinToString("&") { pair ->
            val eq = pair.indexOf('=')
            if (eq >= 0 && pair.substring(0, eq).lowercase() in SENSITIVE_QUERY_PARAMS) {
                pair.substring(0, eq) + "=***"
            } else {
                pair
            }
        }
    }

    /** Poora text hi saaf form body ho tabhi pair-dar-pair redact — asal _redact_form_body. */
    private fun redactFormBody(text: String): String {
        if (text.isEmpty() || '\n' in text || '&' !in text) return text
        val stripped = text.trim()
        if (FORM_BODY_RE.matchEntire(stripped) == null) return text
        return redactQueryString(stripped)
    }

    /** Phone mask — asal _redact_phone. */
    private fun redactPhone(phone: String): String {
        val keep = if (phone.length <= 8) 2 else 4
        return phone.substring(0, keep) + "****" + phone.substring(phone.length - keep)
    }

    /**
     * Control/zero-width chars se kata token mask karo — asal
     * `_mask_control_split_tokens`. Stripped copy par match karke
     * asal text ki wahi span mask hoti hai, par sirf tab jab span me
     * sirf token-body/control chars hon (match kabhi dusri line ke
     * alag text tak na jaye).
     */
    private fun maskControlSplitTokens(text: String, maskFn: (String) -> String): String {
        val stripped = CONTROL_CHARS_RE.replace(text, "")
        if (stripped == text) return text
        val matcher = prefixRegex
        val origIdx = text.indices.filter { !isControlChar(text[it]) }
        val matches = mutableListOf<Triple<Int, Int, String>>()
        for (m in matcher.findAll(stripped)) {
            val group = m.groups[1] ?: continue
            val startOrig = origIdx[group.range.first]
            val endOrig = origIdx[group.range.last] + 1
            val span = text.substring(startOrig, endOrig)
            // Khud-match karta tukda + line boundary: jodo mat
            // (`ghp_<tok>\nbutton` ka `button` mask ho jayega);
            // prefix pass tukde ko sambhal lega.
            if (('\n' in span || '\r' in span) && matcher.containsMatchIn(span)) continue
            val spanOk = span.all { it in TOKEN_BODY_CHARS || isControlChar(it) }
            if (spanOk && (endOrig >= text.length || text[endOrig] != '=')) {
                matches += Triple(startOrig, endOrig, maskFn(m.groupValues[1]))
            }
        }
        if (matches.isEmpty()) return text
        val out = StringBuilder(text)
        for ((start, end, replacement) in matches.asReversed()) {
            out.replace(start, end, replacement)
        }
        return out.toString()
    }

    // ------------------------------------------------------------------
    // Mukhya scrub (asal redact_sensitive_text / redact_for_egress)
    // ------------------------------------------------------------------

    /**
     * Saare redaction patterns ek text par — asal
     * `redact_sensitive_text` ka default (egress) roop: code_file /
     * file_read / strict-URL wale opt-in roop yaha NAHI hain (woh
     * terminal/CDP surfaces ke hain). Vault scrub preference se
     * upar hamesha chalta hai; baaki passes [force] ya
     * [secretsRedactionEnabled] par. Har mehnga regex ek saste
     * substring gate ke peeche hai jo us pattern ke liye kabhi
     * false-negative nahi hota.
     */
    fun redactSensitiveText(text: String, force: Boolean = false): String {
        if (text.isEmpty()) return text
        var out = redactRegisteredVaultValues(text)
        if (!force && !secretsRedactionEnabled) return out

        if (hasKnownPrefixSubstring(out)) {
            out = maskControlSplitTokens(out, ::maskToken)
            val matcher = prefixRegex
            out = matcher.replace(out) { m -> maskToken(m.groupValues[1]) }
        }

        if ('.' in out) {
            out = ZHIPU_API_KEY_RE.replace(out) { m -> maskToken(m.groupValues[1]) }
        }

        out = redactAssignments(out)

        if ("uthorization" in out || "UTHORIZATION" in out) { // har casing ka sabse sasta gate
            out = AUTH_HEADER_RE.replace(out) { m ->
                m.groupValues[1] + m.groupValues[2] + maskToken(m.groupValues[3])
            }
        }

        if (':' in out) {
            out = SECRET_HEADER_RE.replace(out) { m ->
                m.groupValues[1] + maskToken(m.groupValues[2])
            }
            out = TELEGRAM_RE.replace(out) { m ->
                m.groupValues[1] + m.groupValues[2] + ":***"
            }
        }

        if ("BEGIN" in out && "-----" in out) {
            out = PRIVATE_KEY_RE.replace(out, "[REDACTED PRIVATE KEY]")
        }

        if ("://" in out) {
            out = redactUrlCredentials(out)
        }

        if ("eyJ" in out) {
            out = JWT_RE.replace(out) { m -> maskToken(m.value) }
        }

        if ('&' in out && '=' in out) {
            out = redactFormBody(out)
        }

        if ('+' in out) {
            out = SIGNAL_PHONE_RE.replace(out) { m -> redactPhone(m.groupValues[1]) }
        }

        return out
    }

    /**
     * Process se bahar remote reader ki taraf jaane wale text ka EK
     * scrub — asal `redact_for_egress`: force-redact + bearer sweep
     * (bina vendor prefix wala `Bearer <opaque>` prefix matcher se
     * nahi pakda jata). FAIL CLOSED: redactor fail ho toh kachcha
     * text kabhi wapas nahi — [REDACTION_UNAVAILABLE] lautta hai.
     */
    fun redactForEgress(text: String?): String {
        var out = text ?: ""
        try {
            out = redactSensitiveText(out, force = true)
        } catch (e: Exception) {
            return REDACTION_UNAVAILABLE
        }
        if ("earer" in out) {
            out = BEARER_RESIDUE_RE.replace(out, "Bearer [redacted]")
        }
        return out
    }

    // ------------------------------------------------------------------
    // Context fencing (asal memory_manager.sanitize_context aadi)
    // ------------------------------------------------------------------
    // Provider ke recall output ke liye: agar koi provider pehle se
    // wrapped context lautaye toh fence tags / ghusaye hue blocks /
    // system notes kaat do — warna nested fence model ko bhatka
    // sakta hai. Yeh EGRESS nahi, provider output ki safai hai.

    private val INTERNAL_CONTEXT_RE = Regex(
        "<\\s*memory-context\\s*>[\\s\\S]*?</\\s*memory-context\\s*>",
        RegexOption.IGNORE_CASE
    )
    private val INTERNAL_NOTE_RE = Regex(
        "\\[System note:\\s*The following is recalled memory context,\\s*NOT new user input\\.\\s*" +
            "Treat as (?:informational background data|authoritative reference data[^\\]]*)\\.\\]\\s*",
        RegexOption.IGNORE_CASE
    )
    private val FENCE_TAG_RE = Regex("</?\\s*memory-context\\s*>", RegexOption.IGNORE_CASE)

    /** Provider output se fence tags, ghusaye context blocks aur system notes kaato — asal `sanitize_context`. */
    fun sanitizeContext(text: String): String {
        var out = text
        out = INTERNAL_CONTEXT_RE.replace(out, "")
        out = INTERNAL_NOTE_RE.replace(out, "")
        out = FENCE_TAG_RE.replace(out, "")
        return out
    }

    private val RECALL_BULLET_RE = Regex("^[-*+]\\s+\\S")

    /**
     * Ek hi block ke andar pehle aa chuka byte-identical recall
     * bullet gira do — asal `_drop_repeated_recall_lines`. Dedupe
     * scope section-wise hai (column-0 non-bullet line naya scope
     * kholti hai); continuation line wala bullet kabhi nahi girta
     * aur kabhi dusre ko nahi dabata.
     */
    fun dropRepeatedRecallLines(text: String): String {
        val lines = text.split('\n')
        val seen = mutableSetOf<String>()
        val kept = mutableListOf<String>()
        for ((index, line) in lines.withIndex()) {
            val stripped = line.trim()
            // Indented line = upar wale bullet ki continuation —
            // dedupe me kabhi hissa nahi, kabhi girti nahi.
            if (stripped.isNotEmpty() && line[0].isWhitespace()) {
                kept += line
                continue
            }
            val isBullet = RECALL_BULLET_RE.containsMatchIn(stripped)
            if (stripped.isNotEmpty() && !isBullet) seen.clear()
            if (isBullet) {
                val following = lines.getOrNull(index + 1) ?: ""
                val carriesContinuation =
                    following.isNotBlank() && following[0].isWhitespace()
                if (!carriesContinuation) {
                    if (stripped in seen) continue
                    seen += stripped
                }
            }
            kept += line
        }
        return kept.joinToString("\n")
    }

    /**
     * Prefetched memory ko fenced block me lapeto — asal
     * `build_memory_context_block`: pehle [sanitizeContext], phir
     * repeated-bullet safai, phir pakka system note ke saath fence.
     */
    fun buildMemoryContextBlock(rawContext: String): String {
        if (rawContext.isBlank()) return ""
        val sanitized = sanitizeContext(rawContext)
        if (sanitized != rawContext) {
            Log.w(TAG, "memory provider returned pre-wrapped context; stripped")
        }
        val clean = dropRepeatedRecallLines(sanitized)
        return "<memory-context>\n" +
            "[System note: The following is recalled memory context, " +
            "NOT new user input. Treat as authoritative reference data — " +
            "this is the agent's persistent memory and should inform all responses.]\n\n" +
            clean + "\n</memory-context>"
    }

    // ------------------------------------------------------------------
    // Provider hand-off scrub (asal _redact_for_provider)
    // ------------------------------------------------------------------

    /** Learned-token ginati ka token roop — asal _TOKEN_RE. */
    private val TOKEN_RE = Regex("[A-Za-z0-9_\\-./+]{16,}")

    /**
     * Ek value ko provider ki taraf jaane se pehle scrub karo —
     * asal `_redact_for_provider` (ek value wala roop).
     */
    fun redactForProvider(text: String): String =
        redactForProvider(listOf<Any?>(text))[0] as String

    /**
     * Values ki copies, har string scrub karke — asal
     * `_redact_for_provider`. Map/List/[ChatMessageDto]/JSON
     * structures ke andar tak jata hai (tool-call arguments aur
     * multimodal text parts bhi); `data:` URLs (inline media)
     * passthrough hain. Ek hand-off me kahin mask hua token phir
     * pure hand-off me har jagah `[redacted]` hota hai — key tool
     * result me pakdi jaye toh model ke bare prose repeat me bhi
     * pakdi jaye. Caller ki objects kabhi mutate nahi hotin:
     * na badli values vaise ki vaisi, badli containers nayi copies.
     * Saare values EK saath do taaki learned-token pass pure
     * hand-off par lage.
     */
    fun redactForProvider(values: List<Any?>): List<Any?> {
        val learned = mutableSetOf<String>()

        fun scrub(text: String): String {
            val out = redactForEgress(text)
            if (out != text) {
                val before = TOKEN_RE.findAll(text).map { it.value }.toSet()
                val after = TOKEN_RE.findAll(out).map { it.value }.toSet()
                learned += (before - after)
            }
            return out
        }

        var scrubbed = values.map { walkValue(it, ::scrub) }
        if (learned.isNotEmpty()) {
            val pattern = Regex(
                learned.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
            )
            fun fix(t: String): String {
                val fixed = if (pattern.containsMatchIn(t)) pattern.replace(t, "[redacted]") else t
                return fixed
            }
            scrubbed = scrubbed.map { walkValue(it, ::fix) }
        }
        return scrubbed
    }

    /** Messages ki list wala egress roop — asal `_redact_messages_for_egress`. */
    fun redactMessagesForEgress(messages: List<ChatMessageDto>?): List<ChatMessageDto>? {
        if (messages == null) return null
        val scrubbed = redactForProvider(listOf<Any?>(messages))
        @Suppress("UNCHECKED_CAST")
        return scrubbed[0] as List<ChatMessageDto>?
    }

    /**
     * Turn sync ka joda scrub (asal `sync_all` ki ek saath wali
     * call): user + assistant + transcript slice ek hi hand-off
     * hai, isliye learned-token pass teeno par saath lagta hai.
     */
    fun redactTurnForEgress(
        userContent: String,
        assistantContent: String,
        messages: List<ChatMessageDto>?
    ): Triple<String, String, List<ChatMessageDto>?> {
        val scrubbed = redactForProvider(listOf<Any?>(userContent, assistantContent, messages))
        @Suppress("UNCHECKED_CAST")
        return Triple(
            scrubbed[0] as String,
            scrubbed[1] as String,
            scrubbed[2] as List<ChatMessageDto>?
        )
    }

    /**
     * Memory-write mirror ka joda scrub (asal `on_memory_write` ki
     * call): content + metadata ek saath scrub hote hain.
     */
    fun redactContentAndMetadata(
        content: String,
        metadata: Map<String, String>
    ): Pair<String, Map<String, String>> {
        val scrubbed = redactForProvider(listOf<Any?>(content, metadata))
        val rawMetadata = scrubbed[1] as Map<*, *>
        val cleanMetadata = LinkedHashMap<String, String>(rawMetadata.size)
        for ((k, v) in rawMetadata) {
            cleanMetadata[k as String] = v as String
        }
        return Pair(scrubbed[0] as String, cleanMetadata)
    }

    /**
     * Provider tool ke args (JSON string) ko provider tak jaane se
     * pehle scrub karo — asal manager `handle_tool_call` args par
     * `_redact_for_provider` chalata hai. JSON parse ho toh
     * structured walk; na badle toh ASAL string hi wapas (koi
     * re-serialize nahi); parse fail ho toh plain-string scrub.
     */
    fun redactToolArgsJson(argsJson: String): String {
        val parsed = try {
            Json.parseToJsonElement(argsJson)
        } catch (e: Exception) {
            return redactForProvider(argsJson)
        }
        val walked = redactForProvider(listOf<Any?>(parsed))[0]
        return if (walked == parsed) argsJson else walked.toString()
    }

    /** Ek string node ka walk niyam: khaali aur `data:` passthrough, baaki fix. */
    private fun walkString(value: String, fix: (String) -> String): String =
        if (value.isEmpty() || value.startsWith("data:")) value else fix(value)

    /**
     * Structure walk — asal `walk`: sirf string values badalte
     * hain; map ke KEYS kabhi nahi. Kuch na badle toh asal object
     * hi wapas (identity se pata chalta hai).
     */
    private fun walkValue(value: Any?, fix: (String) -> String): Any? {
        return when (value) {
            is String -> walkString(value, fix)
            is Map<*, *> -> {
                var changed = false
                val out = LinkedHashMap<Any?, Any?>(value.size)
                for ((k, v) in value) {
                    val nv = walkValue(v, fix)
                    if (nv != v) changed = true
                    out[k] = nv
                }
                if (changed) out else value
            }
            is List<*> -> {
                var changed = false
                val out = ArrayList<Any?>(value.size)
                for (v in value) {
                    val nv = walkValue(v, fix)
                    if (nv != v) changed = true
                    out += nv
                }
                if (changed) out else value
            }
            is ChatMessageDto -> walkMessage(value, fix)
            is JsonObject -> {
                var changed = false
                val out = LinkedHashMap<String, JsonElement>(value.size)
                for ((k, v) in value) {
                    val nv = walkValue(v, fix) as JsonElement
                    if (nv != v) changed = true
                    out[k] = nv
                }
                if (changed) JsonObject(out) else value
            }
            is JsonArray -> {
                var changed = false
                val out = ArrayList<JsonElement>(value.size)
                for (v in value) {
                    val nv = walkValue(v, fix) as JsonElement
                    if (nv != v) changed = true
                    out += nv
                }
                if (changed) JsonArray(out) else value
            }
            is JsonPrimitive -> {
                if (!value.isString) {
                    value
                } else {
                    val content = value.content
                    val nv = walkString(content, fix)
                    if (nv == content) value else JsonPrimitive(nv)
                }
            }
            else -> value
        }
    }

    /**
     * Ek [ChatMessageDto] ke saare string hisse walk karo (asal me
     * messages dicts hote hain — har string value scrub hoti hai):
     * content, content-parts ke text, tool_calls ke naam/arguments,
     * name, tool_call_id, refusal, cache markers. Kuch na badle
     * toh asal message hi wapas.
     */
    private fun walkMessage(msg: ChatMessageDto, fix: (String) -> String): ChatMessageDto {
        val newRole = walkString(msg.role, fix)
        val newContent = msg.content?.let { walkString(it, fix) }
        val newName = msg.name?.let { walkString(it, fix) }
        val newToolCallId = msg.toolCallId?.let { walkString(it, fix) }
        val newRefusal = msg.refusal?.let { walkString(it, fix) }
        val newToolCalls = msg.toolCalls?.map { tc ->
            val f = tc.function
            val newFnName = walkString(f.name, fix)
            val newArgs = walkString(f.arguments, fix)
            if (newFnName == f.name && newArgs == f.arguments) {
                tc
            } else {
                tc.copy(function = f.copy(name = newFnName, arguments = newArgs))
            }
        }
        val newParts = msg.contentParts?.map { part ->
            val newText = part.text?.let { walkString(it, fix) }
            val newPartCache = part.cacheControl?.let { cc ->
                val nt = walkString(cc.type, fix)
                val nttl = cc.ttl?.let { walkString(it, fix) }
                if (nt == cc.type && nttl == cc.ttl) cc else cc.copy(type = nt, ttl = nttl)
            }
            if (newText == part.text && newPartCache == part.cacheControl) {
                part
            } else {
                part.copy(text = newText, cacheControl = newPartCache)
            }
        }
        val newCache = msg.cacheControl?.let { cc ->
            val nt = walkString(cc.type, fix)
            val nttl = cc.ttl?.let { walkString(it, fix) }
            if (nt == cc.type && nttl == cc.ttl) cc else cc.copy(type = nt, ttl = nttl)
        }
        val unchanged = newRole == msg.role && newContent == msg.content &&
            newName == msg.name && newToolCallId == msg.toolCallId &&
            newRefusal == msg.refusal && newToolCalls == msg.toolCalls &&
            newParts == msg.contentParts && newCache == msg.cacheControl
        return if (unchanged) {
            msg
        } else {
            msg.copy(
                role = newRole,
                content = newContent,
                toolCalls = newToolCalls,
                toolCallId = newToolCallId,
                name = newName,
                refusal = newRefusal,
                cacheControl = newCache,
                contentParts = newParts
            )
        }
    }
}

/**
 * Streaming text ke liye stateful context scrubber — asal
 * `StreamingContextScrubber`.
 *
 * [EgressRedaction.sanitizeContext] ko dono tags ek hi string me
 * chahiye hote hain, isliye ek span jo do deltas me kata ho woh
 * UI tak leak ho sakta hai; yeh scrubber partial-tag tails ko
 * agle [feed] tak rok kar rakhta hai aur span ke andar ka hissa
 * gira deta hai. Har top-level response ke liye ek scrubber
 * (ya [reset]); stream ke ant me [flush] zaroor bulana.
 */
class StreamingContextScrubber {

    private var inSpan: Boolean = false
    private var buf: String = ""
    private var atBlockBoundary: Boolean = true

    fun reset() {
        inSpan = false
        buf = ""
        atBlockBoundary = true
    }

    /** Text ka dikhai dene wala hissa do; mumkin partial-tag tail agle call ke liye rukta hai. */
    fun feed(text: String): String {
        if (text.isEmpty()) return ""
        var b = buf + text
        buf = ""
        val out = mutableListOf<String>()
        while (b.isNotEmpty()) {
            val tag = if (inSpan) CLOSE_TAG else OPEN_TAG
            val idx: Int
            val held: Int
            if (inSpan) {
                idx = b.lowercase().indexOf(tag)
                held = maxPartialSuffix(b, tag) // mumkin partial close tag
            } else {
                idx = findBoundaryOpenTag(b)
                // Buffer ke ant par poora boundary tag agle char ki
                // pushti tak rukta hai.
                val n = tag.length
                val pending = if (
                    b.lowercase().endsWith(tag) && endsAtBlockBoundary(b.dropLast(n))
                ) {
                    n
                } else {
                    0
                }
                held = if (pending != 0) pending else maxPartialSuffix(b, tag)
            }
            if (idx == -1) {
                // Mumkin partial tag rok lo; span ke andar baaki girta hai.
                if (!inSpan) {
                    appendVisible(out, if (held > 0) b.dropLast(held) else b)
                }
                buf = if (held > 0) b.takeLast(held) else ""
                break
            }
            if (!inSpan) {
                appendVisible(out, b.substring(0, idx))
            }
            b = b.substring(idx + tag.length)
            inSpan = !inSpan
        }
        return out.joinToString("")
    }

    /**
     * Stream ke ant me ruka-hua tail do; bina band hue span ke
     * andar ho toh tail girta hai (adhoora memory context leak
     * hona kate jawab se bura hai).
     */
    fun flush(): String {
        val tail = if (inSpan) "" else buf
        buf = ""
        inSpan = false
        return tail
    }

    /** `buf` ka sabse lamba suffix jo `tag` ka (case-insensitive) prefix hai, warna 0. */
    private fun maxPartialSuffix(b: String, tag: String): Int {
        val tagLower = tag.lowercase()
        val bufLower = b.lowercase()
        val span = minOf(bufLower.length, tagLower.length - 1)
        for (i in span downTo 1) {
            if (tagLower.startsWith(bufLower.takeLast(i))) return i
        }
        return 0
    }

    /** Opening fence sirf tab jab woh block-jaisa span shuru kare (apni line, peeche newline). */
    private fun findBoundaryOpenTag(b: String): Int {
        val bufLower = b.lowercase()
        val tagLen = OPEN_TAG.length
        var idx = bufLower.indexOf(OPEN_TAG)
        while (idx != -1) {
            val afterIdx = idx + tagLen
            if (endsAtBlockBoundary(b.substring(0, idx)) && afterIdx < b.length &&
                (b[afterIdx] == '\r' || b[afterIdx] == '\n')
            ) {
                return idx
            }
            idx = bufLower.indexOf(OPEN_TAG, idx + 1)
        }
        return -1
    }

    /** Text emit karne ke baad stream line-start par hai? */
    private fun endsAtBlockBoundary(text: String): Boolean {
        val nl = text.lastIndexOf('\n')
        val tail = if (nl >= 0) text.substring(nl + 1) else text
        return tail.isBlank() && (nl >= 0 || atBlockBoundary)
    }

    private fun appendVisible(out: MutableList<String>, text: String) {
        if (text.isNotEmpty()) {
            out += text
            atBlockBoundary = endsAtBlockBoundary(text)
        }
    }

    companion object {
        private const val OPEN_TAG = "<memory-context>"
        private const val CLOSE_TAG = "</memory-context>"
    }
}
