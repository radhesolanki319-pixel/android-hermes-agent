package com.hermes.agent.config

import java.math.BigDecimal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import com.hermes.agent.config.ConfigTree.arr
import com.hermes.agent.config.ConfigTree.obj
import com.hermes.agent.config.ConfigTree.stringOrNull

/**
 * Config ki jaanch (validation), type badlaav (coercion) aur
 * section-suraksha — PARITY_LIST §4 (asal `hermes_cli/config.py`
 * ke `validate_config_structure`, `_validate_config_key`,
 * `_coerce_config_set_value`, `_check_container_type` aur
 * `config_section_guard.py` ke `guard_section_overwrite` ka
 * Kotlin roop).
 *
 * Sab kuch shudh (pure) hai — koi file/prefs nahi chhoota.
 * Refusals exception se nahi, [ConfigWriteException] se aate
 * hain taaki caller (store) faisla le sake; asal CLI ka
 * `sys.exit` yaha nahi hai.
 */

/** Config set karte waqt mana hone ki wajah (asal ke SystemExit ka roop). */
class ConfigWriteException(message: String) : Exception(message)

/** Asal `ConfigIssue` (config.py) — ek jaanch-chhoot. */
data class ConfigIssue(
    val severity: String, // "error" | "warning"
    val message: String,
    val hint: String = ""
)

/** Section guard ka natija — asal guard_section_overwrite ka return. */
data class SectionGuardResult(
    /** Asli dotted path jispar set hona chahiye (redirect ke baad). */
    val effectiveKey: String,
    /** Jo value asal me set honi chahiye (redirect ke baad badli ho sakti hai). */
    val effectiveValue: JsonElement,
    /** Chetaavni, agar koi ho (force ke saath chalaya gaya overwrite). */
    val warning: String?
)

object ConfigValidation {

    // ---------------------------------------------------------------
    // Chhoti pehchaan (asal _is_structured_value_text / _looks_structured_value)
    // ---------------------------------------------------------------

    private val structuredYamlLineRegex =
        Regex("""^\s*(?:-\s+|[A-Za-z0-9_\"'][^:\n]*:\s*(?:\S.*)?)$""")

    /**
     * Asal `_looks_structured_value` — kya yeh string ek list/map
     * JAISE dikhti hai (YAML ka shakal-pehchaan). JSON `[`/`{` bhi
     * shamil hai kyuki asal YAML 1.2 unhe bhi padhta hai.
     */
    fun looksStructuredValue(raw: String): Boolean {
        val value = raw.trim()
        if (value.isEmpty()) return false
        if (value.startsWith("[") || value.startsWith("{")) return true
        if (!value.contains('\n')) return false
        val lines = value.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return false
        return lines.all { structuredYamlLineRegex.containsMatchIn(it) }
    }

    /**
     * Asal `_is_env_config_key` — kya key ek .env wali credential
     * key hai. Android par .env nahi hoti: aisi keys plain config
     * me KABHI nahi jaati — woh Keystore-wale [com.hermes.agent
     * .providers.ProviderKeyStore] me rehti hain. Yeh jaanch store
     * ki taraf se refusal ke liye hai.
     */
    private val knownEnvKeys: Set<String> = setOf(
        "OPENROUTER_API_KEY", "OPENAI_API_KEY", "ANTHROPIC_API_KEY",
        "ANTHROPIC_TOKEN", "CLAUDE_CODE_OAUTH_TOKEN", "GOOGLE_API_KEY",
        "GEMINI_API_KEY", "GLM_API_KEY", "ZAI_API_KEY", "Z_AI_API_KEY",
        "KIMI_API_KEY", "MINIMAX_API_KEY", "MINIMAX_CN_API_KEY",
        "DEEPSEEK_API_KEY", "DASHSCOPE_API_KEY", "HERMES_Lemon_BASE_URL",
        "HF_TOKEN", "XAI_API_KEY", "NVIDIA_API_KEY", "LM_API_KEY",
        "COPILOT_GITHUB_TOKEN", "GH_TOKEN", "GITHUB_TOKEN",
        "AZURE_FOUNDRY_API_KEY", "EXA_API_KEY", "PARALLEL_API_KEY",
        "FIRECRAWL_API_KEY", "FIRECRAWL_API_URL", "FIRECRAWL_GATEWAY_URL",
        "TOOL_GATEWAY_DOMAIN", "TOOL_GATEWAY_SCHEME", "TOOL_GATEWAY_USER_TOKEN",
        "TAVILY_API_KEY", "BRAVE_SEARCH_API_KEY", "BROWSERBASE_API_KEY",
        "BROWSERBASE_PROJECT_ID", "BROWSER_USE_API_KEY", "FIRECRAWL_BROWSER_TTL",
        "CAMOFOX_URL", "CAMOFOX_API_KEY", "KREA_API_KEY", "FAL_KEY",
        "ELEVENLABS_API_KEY", "MISTRAL_API_KEY", "VOICE_TOOLS_OPENAI_KEY",
        "HONCHO_API_KEY", "HONCHO_BASE_URL", "TELEGRAM_BOT_TOKEN",
        "DISCORD_BOT_TOKEN", "SLACK_BOT_TOKEN", "SLACK_APP_TOKEN",
        "MATTERMOST_TOKEN", "MATRIX_ACCESS_TOKEN", "HERMES_GATEWAY_TOKEN",
        "API_SERVER_KEY", "TERMINAL_SSH_HOST", "TERMINAL_SSH_USER",
        "TERMINAL_SSH_KEY", "TERMINAL_SSH_PASSPHRASE", "SUDO_PASSWORD",
        "MODAL_TOKEN_ID", "MODAL_TOKEN_SECRET", "DAYTONA_API_KEY",
        "GROQ_API_KEY", "PERPLEXITY_API_KEY", "COHERE_API_KEY",
        "TOGETHER_API_KEY", "REPLICATE_API_TOKEN", "HUGGINGFACE_API_KEY"
    )

    /** Kya yeh (upper-case) naam .env-wali credential key hai. */
    fun isEnvConfigKey(key: String): Boolean {
        if (key in knownEnvKeys) return true
        if (key.endsWith("_API_KEY") || key.endsWith("_TOKEN") || key.endsWith("_SECRET")) {
            return true
        }
        if (key.startsWith("TERMINAL_SSH")) return true
        return false
    }

    // ---------------------------------------------------------------
    // Type badlaav — asal _coerce_config_set_value
    // ---------------------------------------------------------------

    private val trueWords = setOf("true", "yes", "on")
    private val falseWords = setOf("false", "no", "off")
    private val nullWords = setOf("null", "none", "~")

    private val yamlJson = Json { ignoreUnknownKeys = true }

    /**
     * Structured-lagti string ko parse karo. JSON pehle (asal YAML
     * bhi JSON superset padhta hai), phir ek chhota YAML-subset:
     * block lists (`- item`) aur line maps (`key: value`).
     * Parse fail ho toh null.
     *
     * Seema (imaandaari): YAML flow style aur gehri YAML shaklein
     * yaha nahi banti — JSON aur upar wale do roop kaafi hain
     * `config set` ke roz ke istemaal ke liye.
     */
    fun parseStructuredValue(text: String): JsonElement? {
        val trimmed = text.trim()
        // JSON koshish
        try {
            val parsed = yamlJson.parseToJsonElement(trimmed)
            if (parsed is JsonArray || parsed is JsonObject) return parsed
        } catch (_: Exception) {
            // JSON nahi — YAML-subset koshish neeche
        }
        val lines = trimmed.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        if (lines.all { it.startsWith("- ") || it == "-" }) {
            val items = ArrayList<JsonElement>()
            for (line in lines) {
                val itemText = line.removePrefix("-").trim()
                items.add(coerceScalarString(itemText))
            }
            return JsonArray(items)
        }
        if (lines.all { it.contains(':') }) {
            val pairs = ArrayList<Pair<String, Any?>>()
            for (line in lines) {
                val idx = line.indexOf(':')
                val k = line.substring(0, idx).trim().trim('"', '\'')
                val v = line.substring(idx + 1).trim()
                pairs.add(k to coerceScalarString(v))
            }
            return obj(*pairs.toTypedArray())
        }
        return null
    }

    /** Ek chhoti scalar string ko bool/int/float/string me badlo (YAML jaisi samajh). */
    private fun coerceScalarString(text: String): JsonElement {
        val lower = text.lowercase()
        if (lower in trueWords) return JsonPrimitive(true)
        if (lower in falseWords) return JsonPrimitive(false)
        if (lower in nullWords || text.isEmpty()) return JsonNull
        ConfigTree.parsePythonInt(text)?.let { return JsonPrimitive(it) }
        val asDouble = text.toDoubleOrNull()
        if (asDouble != null && asDouble.isFinite()) {
            val exact = try {
                BigDecimal(text) == BigDecimal.valueOf(asDouble)
            } catch (_: Exception) {
                false
            }
            if (exact) return JsonPrimitive(asDouble)
        }
        // YAML quotes hatana
        if (text.length >= 2 &&
            ((text.startsWith("\"") && text.endsWith("\"")) ||
                (text.startsWith("'") && text.endsWith("'")))
        ) {
            return JsonPrimitive(text.substring(1, text.length - 1))
        }
        return JsonPrimitive(text)
    }

    /**
     * Asal `_coerce_config_set_value` — `config set` ke liye
     * string value ko sahi type me badlo.
     *
     * @param defaultLeaf is dotted key ka DEFAULT_CONFIG patta
     *   (string ho toh value vaise ki vaisi rehti hai — model IDs
     *   aur naam kabhi number/bool nahi bante).
     */
    fun coerceConfigSetValue(keyPath: String, rawValue: String, defaultLeaf: JsonElement?): JsonElement {
        if (looksStructuredValue(rawValue)) {
            val parsed = parseStructuredValue(rawValue)
            if (parsed == null) {
                throw ConfigWriteException(
                    "Refusing to set '$keyPath': the value looks like a YAML " +
                        "list or mapping but could not be parsed:\n  $rawValue\n" +
                        "It would be saved as a literal string and break the config loader."
                )
            }
            // Parse hokar scalar bana toh asal string hi rakho (asal ka vyavhaar).
            if (parsed is JsonPrimitive && !parsed.isString) return JsonPrimitive(rawValue)
            return parsed
        }
        // String-default wala patta: value vaise ki vaisi (model id "7" bhi string).
        val defaultIsString = defaultLeaf is JsonPrimitive && defaultLeaf.isString
        if (defaultIsString) {
            if (keyPath == "model") {
                // Nanga `model` set: sirf tab parse karo jab asal
                // ne bhi kiya hota (dict/list shape) — upar ho gaya.
                return JsonPrimitive(rawValue)
            }
            return JsonPrimitive(rawValue)
        }
        return coerceScalarString(rawValue)
    }

    /** Asal `default_value_for_key` — DEFAULT_CONFIG se dotted key ka default patta. */
    fun defaultValueForKey(keyPath: String): JsonElement? {
        val defaults = ConfigDefaults.DEFAULT_CONFIG
        val parts = ConfigTree.splitKeyPath(keyPath)
        return ConfigTree.getNested(defaults, parts)
    }

    // ---------------------------------------------------------------
    // Container type suraksha — asal _check_container_type
    // ---------------------------------------------------------------

    /**
     * Asal `_check_container_type` — value ka container roop
     * (list/mapping) slot ke ummeed roop se mel khata hai ya nahi.
     * Galat ho toh [ConfigWriteException] (ya force par warning
     * string return hota hai).
     *
     * @param rawConfig mojooda user config (ummeed roop ke teesre srot ke liye)
     * @return chetaavni string (force-overwrite par) ya null
     */
    fun checkContainerType(
        keyPath: String,
        value: JsonElement,
        rawConfig: JsonObject,
        force: Boolean
    ): String? {
        if (value !is JsonObject && value !is JsonArray) {
            // Scalar ko one-item-list me badalna (asal ka niyam).
            // Yeh store ki taraf se hota hai; yaha sirf jaanch hai.
            return null
        }
        val valueKind = if (value is JsonArray) "list" else "mapping"
        var expected: String? = ConfigDefaults.KNOWN_CONTAINER_TYPES[keyPath]
        if (expected == null) {
            val defaultNode = defaultValueForKey(keyPath)
            if (defaultNode is JsonArray) expected = "list"
            if (defaultNode is JsonObject) expected = "mapping"
        }
        if (expected == null) {
            val current = ConfigTree.getNested(rawConfig, ConfigTree.splitKeyPath(keyPath))
            if (current is JsonArray) expected = "list"
            if (current is JsonObject) expected = "mapping"
        }
        if (expected == null || expected == valueKind) return null
        // List slot me gair-list: force bhi nahi chalta (asal).
        if (expected == "list") {
            throw ConfigWriteException(
                "'$keyPath' must be a list, not a $valueKind. " +
                    "Refusing to write a $valueKind into a list-typed slot " +
                    "(it would silently break readers that iterate it)."
            )
        }
        // Mapping slot me list
        if (!force) {
            throw ConfigWriteException(
                "'$keyPath' is a mapping (keys → values), but the value " +
                    "you gave is a $valueKind. Refusing to overwrite it — " +
                    "set a leaf key instead (e.g. '$keyPath.<name>'), or " +
                    "pass force to replace the whole mapping."
            )
        }
        return "Overwrote mapping at '$keyPath' with a list (forced)."
    }

    /** Scalar ko one-item-list slot ke liye taiyaar karo (asal ka niyam). */
    fun coerceScalarAsList(keyPath: String, value: JsonElement, rawConfig: JsonObject): JsonElement {
        if (value is JsonObject || value is JsonArray) return value
        if (value == JsonNull) return value
        var expected: String? = ConfigDefaults.KNOWN_CONTAINER_TYPES[keyPath]
        if (expected == null) {
            val defaultNode = defaultValueForKey(keyPath)
            if (defaultNode is JsonArray) expected = "list"
        }
        if (expected == null) {
            val current = ConfigTree.getNested(rawConfig, ConfigTree.splitKeyPath(keyPath))
            if (current is JsonArray) expected = "list"
        }
        val isOneItemKey = keyPath in ConfigDefaults.SCALAR_AS_ONE_ITEM_LIST_KEYS
        return if (expected == "list" || isOneItemKey) arr(value) else value
    }

    // ---------------------------------------------------------------
    // Section guard — asal config_section_guard.py
    // ---------------------------------------------------------------

    /**
     * Asal `guard_section_overwrite` — ek akeli (single-segment)
     * key par poora section container se badalna / scalar daalna.
     * CLI ke print+exit ki jagah natija/exception.
     */
    fun guardSectionOverwrite(
        key: String,
        value: JsonElement,
        rawConfig: JsonObject,
        force: Boolean
    ): SectionGuardResult {
        val normalized = key.trim().trim('.')
        if (normalized.isEmpty() || normalized.contains('.')) {
            return SectionGuardResult(normalized, value, null)
        }
        val existing = rawConfig[normalized]
        if (existing !is JsonObject) {
            return SectionGuardResult(normalized, value, null)
        }
        val isContainerValue = value is JsonObject || value is JsonArray
        if (normalized == "model" && !isContainerValue) {
            // model: <scalar> ka asal matlab model.default hai.
            return SectionGuardResult("model.default", value, null)
        }
        if (!isContainerValue && !force) {
            val subkeys = existing.keys.take(8).joinToString(", ")
            val more = if (existing.size > 8) ", …" else ""
            throw ConfigWriteException(
                "Refusing to overwrite the '$normalized' section " +
                    "(which has keys: $subkeys$more) with a scalar value. " +
                    "Set a leaf key instead (e.g. '$normalized.<key>'), or " +
                    "pass force to replace the whole section."
            )
        }
        if (isContainerValue && !force) {
            throw ConfigWriteException(
                "Refusing to overwrite the '$normalized' section with a " +
                    "container value without force — pass force to replace " +
                    "the whole section, or set a leaf key instead."
            )
        }
        return SectionGuardResult(
            normalized,
            value,
            "Replaced the whole '$normalized' section (forced)."
        )
    }

    // ---------------------------------------------------------------
    // Key jaanch — asal _validate_config_key (+ did-you-mean)
    // ---------------------------------------------------------------

    /** Asal `_levenshtein_ratio` ki jagah LCS-ratio (difflib ka kareebi roop). */
    fun similarityRatio(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        // LCS length
        val prev = IntArray(b.length + 1)
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                curr[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1
                else maxOf(prev[j], curr[j - 1])
            }
            for (j in 0..b.length) {
                prev[j] = curr[j]
                curr[j] = 0
            }
        }
        val lcs = prev[b.length].toDouble()
        return 2.0 * lcs / (a.length + b.length)
    }

    private fun closeMatches(word: String, possibilities: Collection<String>, cutoff: Double = 0.6): List<String> {
        return possibilities
            .map { it to similarityRatio(word, it) }
            .filter { it.second >= cutoff }
            .sortedByDescending { it.second }
            .take(3)
            .map { it.first }
    }

    /**
     * Asal `_validate_config_key` — kya dotted key jaani-pehchaani
     * hai. Galat ho toh [ConfigWriteException] (suggestion ke
     * saath, asal ke ValueError jaisa).
     */
    fun validateConfigKey(keyPath: String) {
        val parts = keyPath.split('.')
        val first = parts.firstOrNull() ?: throw ConfigWriteException("Empty config key.")
        if (first.startsWith("_")) return
        if (first in ConfigDefaults.DYNAMIC_TOP_LEVEL_KEYS && parts.size >= 2) {
            val providerName = parts[1]
            if (providerName.isBlank()) {
                throw ConfigWriteException(
                    "custom_providers key requires a provider name: '$keyPath'."
                )
            }
            return
        }
        if (first in ConfigDefaults.PLATFORM_CONTAINER_KEYS) return
        if (first in ConfigDefaults.OPEN_SUBKEY_TOP_LEVEL_KEYS) return

        // DEFAULT_CONFIG ke andar jaanch
        var node: JsonElement? = ConfigDefaults.DEFAULT_CONFIG
        var depth = 0
        while (depth < parts.size) {
            val segment = parts[depth]
            val current = node
            if (current is JsonObject && segment in current) {
                node = current[segment]
                depth++
                continue
            }
            if (current is JsonObject && current.isNotEmpty()) {
                // Galat sub-key — asal sirf parent-level par sujhata hai;
                // gehre galat naam ko woh chhod deta hai. Yaha asal ki
                // tarah: agar segment bilkul ajnabi hai toh sujhav do.
                val suggestion = closeMatches(segment, current.keys).firstOrNull()
                if (suggestion != null && depth > 0) {
                    val parentPath = parts.subList(0, depth).joinToString(".")
                    throw ConfigWriteException(
                        "'$keyPath' is not a known config key. " +
                            "Did you mean '$parentPath.$suggestion'?"
                    )
                }
            }
            break
        }
        if (depth == parts.size) return
        if (depth > 0 && node != null) {
            // Jaane hue section ke andar azaad sub-key (auxiliary.<task> jaise).
            return
        }
        // Root hi ajnabi
        val allRoots = ConfigDefaults.KNOWN_ROOT_KEYS
        if (first in allRoots) return
        val suggestion = closeMatches(first, allRoots).firstOrNull()
        if (suggestion != null) {
            throw ConfigWriteException(
                "'$keyPath' is not a known config key. Did you mean '$suggestion'?"
            )
        }
        throw ConfigWriteException("'$keyPath' is not a known config key.")
    }

    // ---------------------------------------------------------------
    // Poori config ki jaanch — asal validate_config_structure
    // ---------------------------------------------------------------

    /**
     * Ek custom_providers/fallback entry ke required fields jaancho.
     * Asal `_validate_fallback_entry` + custom provider checks.
     */
    private fun validateProviderEntry(
        entry: JsonElement?,
        label: String,
        issues: MutableList<ConfigIssue>
    ) {
        if (entry !is JsonObject) {
            issues.add(ConfigIssue("error", "$label entry is not a mapping."))
            return
        }
        val provider = entry["provider"].stringOrNull()?.trim().orEmpty()
        val model = (entry["model"] ?: entry["default"]).stringOrNull()?.trim().orEmpty()
        if (provider.isEmpty()) {
            issues.add(ConfigIssue("error", "$label entry is missing 'provider'."))
        }
        if (model.isEmpty()) {
            issues.add(ConfigIssue("error", "$label entry is missing 'model'."))
        }
    }

    /**
     * Asal `validate_config_structure` — merged config ki jaanch.
     * @param webBackendKnown asal me tools-registry se aata hai;
     *   Android par woh jaanch abhi §6 (web tools) ke saath aayegi,
     *   yaha band hai (koi jhooti chetaavni nahi).
     */
    fun validateConfigStructure(config: JsonObject): List<ConfigIssue> {
        val issues = ArrayList<ConfigIssue>()

        // voice.submit_mode
        val submitMode = ConfigTree.getNested(config, "voice.submit_mode").stringOrNull()
        if (submitMode != null && submitMode !in setOf("direct", "draft")) {
            issues.add(
                ConfigIssue(
                    "error",
                    "voice.submit_mode '$submitMode' is not valid — must be 'direct' or 'draft'."
                )
            )
        }

        // timezone — IANA naam load hona chahiye (asal zoneinfo jaisa)
        val timezone = config["timezone"].stringOrNull()?.trim().orEmpty()
        if (timezone.isNotEmpty()) {
            val ok = try {
                java.time.ZoneId.of(timezone)
                true
            } catch (_: Exception) {
                false
            }
            if (!ok) {
                issues.add(
                    ConfigIssue(
                        "error",
                        "timezone '$timezone' is not a recognised IANA timezone " +
                            "(e.g. 'Asia/Kolkata', 'UTC')."
                    )
                )
            }
        }

        // custom_providers — list honi chahiye
        when (val customProviders = config["custom_providers"]) {
            is JsonObject -> {
                if (customProviders.isNotEmpty()) {
                    issues.add(
                        ConfigIssue(
                            "error",
                            "custom_providers is a mapping, but it must be a LIST of " +
                                "provider entries. Wrap each provider in '- name: ...' form."
                        )
                    )
                }
            }
            is JsonArray -> {
                customProviders.forEachIndexed { index, entry ->
                    val label = "custom_providers[$index]"
                    if (entry !is JsonObject) {
                        issues.add(ConfigIssue("error", "$label is not a mapping."))
                        return@forEachIndexed
                    }
                    for (required in listOf("name", "base_url")) {
                        val v = entry[required]
                        if (v == null || v == JsonNull ||
                            (v is JsonPrimitive && v.isString && v.content.isBlank())
                        ) {
                            issues.add(
                                ConfigIssue("error", "$label is missing required field '$required'.")
                            )
                        }
                    }
                    if ("fallback_model" in entry) {
                        issues.add(
                            ConfigIssue(
                                "error",
                                "$label contains 'fallback_model' — fallback_model belongs " +
                                    "at the top level of the config, not inside a provider entry."
                            )
                        )
                    }
                    // Ajnabi fields par sirf hint-level chetaavni asal nahi deta;
                    // yaha bhi nahi (chup rehna asal ka vyavhaar hai).
                }
                val hasModelSection = config["model"].let {
                    it != null && it != JsonNull &&
                        !(it is JsonPrimitive && it.isString && it.content.isBlank())
                }
                if (customProviders.isNotEmpty() && !hasModelSection) {
                    issues.add(
                        ConfigIssue(
                            "warning",
                            "custom_providers is set but no top-level 'model' section " +
                                "selects one — the agent may not use these providers."
                        )
                    )
                }
            }
            else -> Unit
        }

        // fallback_model — dict ya list of dicts, provider+model zaroori
        when (val fallback = config["fallback_model"]) {
            is JsonObject -> validateProviderEntry(fallback, "fallback_model", issues)
            is JsonArray -> fallback.forEachIndexed { index, entry ->
                validateProviderEntry(entry, "fallback_model[$index]", issues)
            }
            null, JsonNull -> Unit
            else -> issues.add(
                ConfigIssue("error", "fallback_model must be a mapping or a list of mappings.")
            )
        }

        // Root par galat jagah wale provider fields
        for (key in config.keys) {
            if (key in ConfigDefaults.CUSTOM_PROVIDER_LIKE_FIELDS &&
                key !in ConfigDefaults.KNOWN_ROOT_KEYS
            ) {
                issues.add(
                    ConfigIssue(
                        "warning",
                        "Top-level '$key' looks like a custom-provider field placed at " +
                            "the root. It belongs inside a custom_providers entry " +
                            "(or under 'model.$key')."
                    )
                )
            }
        }

        // Quoted-container chetaavni (finding only — asal kabhi rewrite nahi karta)
        for (slot in ConfigDefaults.KNOWN_CONTAINER_TYPES.keys) {
            val value = ConfigTree.getNested(config, ConfigTree.splitKeyPath(slot))
            if (value is JsonPrimitive && value.isString &&
                looksStructuredValue(value.content)
            ) {
                val parsed = try {
                    parseStructuredValue(value.content)
                } catch (_: Exception) {
                    null
                }
                if (parsed is JsonArray || parsed is JsonObject) {
                    issues.add(
                        ConfigIssue(
                            "warning",
                            "'$slot' holds a quoted string that looks like a " +
                                "${if (parsed is JsonArray) "list" else "mapping"} — " +
                                "it will be read as a plain string, not a container."
                        )
                    )
                }
            }
        }

        return issues
    }
}
