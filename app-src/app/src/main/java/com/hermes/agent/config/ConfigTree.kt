package com.hermes.agent.config

import java.math.BigDecimal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Config tree ke mool auzaar — PARITY_LIST §4 (asal `hermes_cli`
 * ke config package ka Kotlin roop).
 *
 * Asal Hermes me config ek YAML mapping (nested dict/list/scalar)
 * hota hai; Android par wahi tree [JsonElement] se banta hai —
 * shape bilkul wahi hai: [JsonObject] = mapping, [JsonArray] =
 * list, [JsonPrimitive] = scalar, [JsonNull] = YAML null.
 * Saare function shudh (pure) hain: input tree kabhi badla nahi
 * jata, naya tree lautta hai — asal ke deepcopy wale vyavhaar
 * jaisa.
 *
 * Yaha port hue asal function: `_split_key_path`,
 * `_greedy_literal_match`, `_phantom_sibling`, `_set_nested`,
 * `_get_nested`/`_locate_nested`, `_unset_nested`, `_deep_merge`,
 * `cfg_get`, `_strip_default_values`, `_explicit_config_paths`,
 * `_expand_env_vars` (+ `_env_ref_var_name` /
 * `_is_non_env_secret_ref`), `_normalize_root_model_keys`,
 * `_normalize_max_turns_config`, `_canonicalize_config`,
 * `split_model_config_default`, `coerce_provider_id` aur
 * `resolve_turn_limit`.
 */
object ConfigTree {

    // ---------------------------------------------------------------
    // Chhote builder + accessor helpers
    // ---------------------------------------------------------------

    /** Kotlin value -> config tree node. Map/List ande se badlte hain. */
    fun Any?.toJsonElement(): JsonElement = when (this) {
        null -> JsonNull
        is JsonElement -> this
        is Boolean -> JsonPrimitive(this)
        is Int -> JsonPrimitive(this.toLong())
        is Long -> JsonPrimitive(this)
        is Double -> JsonPrimitive(this)
        is Float -> JsonPrimitive(this.toDouble())
        is String -> JsonPrimitive(this)
        is Map<*, *> -> {
            val out = LinkedHashMap<String, JsonElement>()
            for ((k, v) in this) out[k.toString()] = v.toJsonElement()
            JsonObject(out)
        }
        is List<*> -> JsonArray(map { it.toJsonElement() })
        else -> JsonPrimitive(toString())
    }

    /** `obj("a" to 1, "b" to "x")` — defaults tree banane ke liye. */
    fun obj(vararg pairs: Pair<String, Any?>): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        for ((k, v) in pairs) out[k] = v.toJsonElement()
        return JsonObject(out)
    }

    /** `arr(1, "x", true)` — defaults tree banane ke liye. */
    fun arr(vararg items: Any?): JsonArray = JsonArray(items.map { it.toJsonElement() })

    /** Gehri nakal — JsonElement immutable hai, phir bhi asal ke deepcopy jaisa alag map/list banta hai. */
    fun deepCopy(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> {
            val out = LinkedHashMap<String, JsonElement>()
            for ((k, v) in element) out[k] = deepCopy(v)
            JsonObject(out)
        }
        is JsonArray -> JsonArray(element.map { deepCopy(it) })
        else -> element
    }

    fun deepCopy(tree: JsonObject): JsonObject = deepCopy(tree as JsonElement) as JsonObject

    /** Python ki truthiness: None/False/0/""/[]/{} jhooth, baaki sach. */
    fun truthy(value: JsonElement?): Boolean = when (value) {
        null, JsonNull -> false
        is JsonPrimitive -> when {
            value.isString -> value.content.isNotEmpty()
            value.booleanOrNull != null -> value.booleanOrNull == true
            value.longOrNull != null -> value.longOrNull != 0L
            value.doubleOrNull != null -> value.doubleOrNull != 0.0
            else -> value.content.isNotEmpty()
        }
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> value.isNotEmpty()
    }

    /** String roop — sirf asal string primitive; number/bool ko string nahi banata. */
    fun JsonElement?.stringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** JsonObject me ek entry jodo/badlo — naya JsonObject (Map.plus Map deta hai, isliye yeh helper). */
    fun JsonObject.plusEntry(key: String, value: JsonElement): JsonObject =
        JsonObject(this + (key to value))

    /** Bool roop — sirf asal bool primitive. */
    fun JsonElement?.boolOrNull(): Boolean? =
        (this as? JsonPrimitive)?.booleanOrNull

    /** Poora number — int primitive, ya float jiska fractional hissa zero ho. */
    fun JsonElement?.longOrNull(): Long? {
        val prim = this as? JsonPrimitive ?: return null
        if (prim.isString) return null
        prim.longOrNull?.let { return it }
        val d = prim.doubleOrNull ?: return null
        return if (d.isFinite() && d == Math.floor(d)) d.toLong() else null
    }

    /** Number roop — int/float dono. */
    fun JsonElement?.doubleOrNull(): Double? {
        val prim = this as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return prim.doubleOrNull
    }

    /**
     * Python `==` jaisi dheeli barabari — khaas taur par numbers ke
     * liye (Python me 24 == 24.0 sach hai; JSON me "24" aur "24.0"
     * alag literals hain). Stale-default jaanch aur default-strip
     * me istemal hoti hai.
     */
    fun looseEquals(a: JsonElement?, b: JsonElement?): Boolean {
        if (a == b) return true
        if (a == null || b == null) return false
        val da = numericDecimal(a)
        val db = numericDecimal(b)
        if (da != null && db != null) return da.compareTo(db) == 0
        return false
    }

    private fun numericDecimal(value: JsonElement): BigDecimal? {
        val prim = value as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return try {
            BigDecimal(prim.content)
        } catch (e: NumberFormatException) {
            null
        }
    }

    // ---------------------------------------------------------------
    // Dotted path: split / greedy match / get / set / unset
    // ---------------------------------------------------------------

    /**
     * Asal `_split_key_path`: dotted path todo, par backslash se
     * escape hua dot (`a\.b`) ek hi hisse me rehta hai. Kisi aur
     * akshar se pehle ka backslash vaise ka vaisa rehta hai.
     */
    fun splitKeyPath(key: String): List<String> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < key.length) {
            val ch = key[i]
            if (ch == '\\' && key.getOrNull(i + 1) == '.') {
                current.append('.')
                i += 2
                continue
            }
            if (ch == '.') {
                parts.add(current.toString())
                current.setLength(0)
            } else {
                current.append(ch)
            }
            i += 1
        }
        parts.add(current.toString())
        return parts
    }

    /**
     * Asal `_greedy_literal_match`: maujooda mapping me sabse lamba
     * literal key jo aage ke N segments ko jod kar bane (model IDs
     * jaise `grok-4.6` me dot hota hai — andha split galat jagah
     * le jata hai). Lautta hai (literalKey, kharche hue segments).
     */
    fun greedyLiteralMatch(container: JsonObject, parts: List<String>): Pair<String, Int>? {
        if (parts.isEmpty()) return null
        for (n in parts.size downTo 1) {
            val joined = parts.subList(0, n).joinToString(".")
            if (container.containsKey(joined)) return joined to n
        }
        return null
    }

    /**
     * Asal `_phantom_sibling`: maujooda literal dotted key jise naya
     * intermediate mapping `part` bana kar chhupa dega (`grok-4`
     * banaana jab `grok-4.5` pehle se hai) — aisi write mana hai.
     */
    fun phantomSibling(container: JsonObject, part: String): String? {
        val prefix = "$part."
        return container.keys.firstOrNull { it.startsWith(prefix) }
    }

    /**
     * Asal `_get_nested`: dotted path se value; na mile toh null.
     * (Python `_MISSING` sentinel deta hai; yaha "nahi hai" ke liye
     * null hai aur asal JsonNull ek alag, maujood value hai.)
     */
    fun getNested(root: JsonObject, dottedKey: String): JsonElement? =
        getNested(root, splitKeyPath(dottedKey))

    fun getNested(root: JsonObject, parts: List<String>): JsonElement? {
        var current: JsonElement = root
        var i = 0
        while (i < parts.size) {
            val remaining = parts.subList(i, parts.size)
            when (current) {
                is JsonArray -> {
                    val idx = remaining[0].toIntOrNull() ?: return null
                    if (idx < 0 || idx >= current.size) return null
                    current = current[idx]
                    i += 1
                }
                is JsonObject -> {
                    val match = greedyLiteralMatch(current, remaining) ?: return null
                    current = current[match.first] ?: return null
                    i += match.second
                }
                else -> return null
            }
        }
        return current
    }

    /**
     * Asal `_set_nested`: dotted path par value rakho, beech ke
     * mapping khud bante hain. Numeric segment list ko index karta
     * hai (index pehle se hona chahiye — list kabhi badhti nahi).
     * Phantom sibling par [IllegalArgumentException]; scalar ke
     * andar ghusne par [IllegalStateException] — asal ke
     * ValueError/TypeError ke roop.
     */
    fun setNested(root: JsonObject, dottedKey: String, value: JsonElement): JsonObject {
        val parts = splitKeyPath(dottedKey)
        return setInto(root, parts, value, dottedKey) as JsonObject
    }

    private fun setInto(
        current: JsonElement,
        parts: List<String>,
        value: JsonElement,
        fullKey: String
    ): JsonElement {
        if (current is JsonArray) {
            val part = parts[0]
            val idx = part.toIntOrNull()
                ?: throw IllegalStateException(
                    "Cannot navigate into list at key '$fullKey': segment '$part' is not a numeric index"
                )
            if (idx < 0 || idx >= current.size) {
                throw IndexOutOfBoundsException(
                    "Cannot set list index $idx at key '$fullKey': list has ${current.size} item(s)"
                )
            }
            val items = current.toMutableList()
            if (parts.size == 1) {
                items[idx] = value
            } else {
                items[idx] = setInto(current[idx], parts.subList(1, parts.size), value, fullKey)
            }
            return JsonArray(items)
        }
        if (current is JsonObject) {
            val match = greedyLiteralMatch(current, parts)
            if (match != null) {
                val (key, consumed) = match
                val out = LinkedHashMap(current)
                if (consumed == parts.size) {
                    out[key] = value
                    return JsonObject(out)
                }
                var child: JsonElement = current[key] ?: JsonNull
                // Dict/list bacha kar rakho; scalar ki jagah naya mapping.
                if (child !is JsonObject && child !is JsonArray) child = JsonObject(emptyMap())
                out[key] = setInto(child, parts.subList(consumed, parts.size), value, fullKey)
                return JsonObject(out)
            }
            val part = parts[0]
            val out = LinkedHashMap(current)
            if (parts.size == 1) {
                out[part] = value
                return JsonObject(out)
            }
            val shadowed = phantomSibling(current, part)
            if (shadowed != null) {
                val escaped = shadowed.replace(".", "\\.")
                throw IllegalArgumentException(
                    "Refusing to create nested key '$part' in '$fullKey': the mapping " +
                        "already contains a literal key '$shadowed' that contains a dot. If you " +
                        "meant that key, escape its dots with a backslash (e.g. $escaped)."
                )
            }
            val child: JsonElement = current[part] ?: JsonObject(emptyMap())
            out[part] = setInto(child, parts.subList(1, parts.size), value, fullKey)
            return JsonObject(out)
        }
        throw IllegalStateException(
            "Cannot navigate into ${typeName(current)} at key '$fullKey'"
        )
    }

    private fun typeName(value: JsonElement): String = when (value) {
        is JsonObject -> "dict"
        is JsonArray -> "list"
        JsonNull -> "NoneType"
        is JsonPrimitive -> if (value.isString) "str" else "number/bool"
    }

    /**
     * Asal `_unset_nested`: dotted path ki value hatao; true agar
     * thi. Khali ho gaye dict containers saath me gir jate hain;
     * user ki khali lists aur bhare sibling bache rehte hain.
     */
    fun unsetNested(root: JsonObject, dottedKey: String): Pair<JsonObject, Boolean> {
        val parts = splitKeyPath(dottedKey)
        val (newRoot, removed) = unsetFrom(root, parts)
        return (newRoot as? JsonObject ?: JsonObject(emptyMap())) to removed
    }

    /** Lautta hai (naya node, kuch hata ya nahi). */
    private fun unsetFrom(current: JsonElement, parts: List<String>): Pair<JsonElement, Boolean> {
        if (current is JsonArray) {
            val idx = parts[0].toIntOrNull() ?: return current to false
            if (idx < 0 || idx >= current.size) return current to false
            val items = current.toMutableList()
            if (parts.size == 1) {
                items.removeAt(idx)
                return JsonArray(items) to true
            }
            val (child, removed) = unsetFrom(current[idx], parts.subList(1, parts.size))
            if (!removed) return current to false
            if (child is JsonObject && child.isEmpty()) items.removeAt(idx) else items[idx] = child
            return JsonArray(items) to true
        }
        if (current is JsonObject) {
            val match = greedyLiteralMatch(current, parts) ?: return current to false
            val (key, consumed) = match
            val out = LinkedHashMap(current)
            if (consumed == parts.size) {
                out.remove(key)
                return JsonObject(out) to true
            }
            val (child, removed) = unsetFrom(
                current[key] ?: return current to false,
                parts.subList(consumed, parts.size)
            )
            if (!removed) return current to false
            if (child is JsonObject && child.isEmpty()) out.remove(key) else out[key] = child
            return JsonObject(out) to true
        }
        return current to false
    }

    /**
     * Asal `cfg_get`: alag-alag keys se nested walk; koi bhi hop
     * miss ho toh null. Explicit JsonNull value vaise ki vaisi
     * milti hai (default sirf ghayab key par).
     */
    fun cfgGet(tree: JsonObject?, vararg keys: String): JsonElement? {
        var node: JsonElement = tree ?: return null
        for (key in keys) {
            val obj = node as? JsonObject ?: return null
            if (!obj.containsKey(key)) return null
            node = obj[key] ?: return null
        }
        return node
    }

    // ---------------------------------------------------------------
    // Deep merge / default strip
    // ---------------------------------------------------------------

    /**
     * Asal `_deep_merge`: override ko base par gholo — dict par
     * dict ghulta hai (sibling defaults bache rehte hain), aur
     * dict section par null (khaali YAML section) udey nahi karta.
     */
    fun deepMerge(base: JsonObject, override: JsonObject): JsonObject {
        val result = LinkedHashMap(base)
        for ((key, value) in override) {
            val existing = result[key]
            if (existing is JsonObject && value is JsonObject) {
                result[key] = deepMerge(existing, value)
            } else if (!(existing is JsonObject && value == JsonNull)) {
                result[key] = deepCopy(value)
            }
        }
        return JsonObject(result)
    }

    /**
     * Asal `_explicit_config_paths`: RAW config me saaf taur par
     * maujood leaf raaste — taaki normalization se aaye hue value
     * kabhi user-ke-rakhe na samjhe jayein.
     */
    fun explicitConfigPaths(config: JsonObject): Set<List<String>> {
        val paths = LinkedHashSet<List<String>>()
        fun walk(value: JsonElement, path: List<String>) {
            if (value is JsonObject) {
                for ((k, child) in value) walk(child, path + k)
            } else if (path.isNotEmpty()) {
                paths.add(path)
            }
        }
        walk(config, emptyList())
        return paths
    }

    /**
     * Asal `_strip_default_values`: woh keys hatao jinki value
     * default ke barabar hai. [preserveKeys] wale raaste (user ne
     * saaf rakhe hon) hamesha bache rehte hain; `_config_version`
     * hamesha bacha rehta hai. Jin dicts ke saare bachche gir
     * jayein woh khud bhi gir jate hain.
     */
    fun stripDefaultValues(
        config: JsonObject,
        defaults: JsonObject,
        preserveKeys: Set<List<String>> = emptySet()
    ): JsonObject {
        val preserve = preserveKeys + setOf(listOf("_config_version"))
        val (stripped, dropped) = strip(config, defaults, emptyList(), preserve)
        return if (dropped) JsonObject(emptyMap()) else stripped as JsonObject
    }

    /** (bacha hua node, gira ya nahi) */
    private fun strip(
        value: JsonElement,
        default: JsonElement?,
        path: List<String>,
        preserve: Set<List<String>>
    ): Pair<JsonElement, Boolean> {
        if (path in preserve) return deepCopy(value) to false
        if (value is JsonObject && value.isNotEmpty()) {
            val defaultObj = default as? JsonObject
            val out = LinkedHashMap<String, JsonElement>()
            for ((k, child) in value) {
                val (strippedChild, childDropped) =
                    strip(child, defaultObj?.get(k), path + k, preserve)
                if (!childDropped) out[k] = strippedChild
            }
            return if (out.isEmpty()) JsonNull to true else JsonObject(out) to false
        }
        return if (looseEquals(value, default)) JsonNull to true else deepCopy(value) to false
    }

    // ---------------------------------------------------------------
    // ${VAR} vistar (env expansion)
    // ---------------------------------------------------------------

    private val envRefRegex = Regex("""\$\{([^}]+)\}""")

    /** SecretRef body ek env naam hai ya nahi — asal `_is_non_env_secret_ref`. */
    fun isNonEnvSecretRef(ref: String): Boolean {
        if (":" !in ref) return false
        return Regex("""^[a-z][a-z0-9_-]*:""").containsMatchIn(ref)
    }

    /** `${...}` body ka env naam; ghair-env source ya khaali `env:` par null. Asal `_env_ref_var_name`. */
    fun envRefVarName(ref: String): String? {
        val trimmed = ref.trim()
        if (trimmed.startsWith("env:")) {
            return trimmed.substring(4).trim().ifEmpty { null }
        }
        if (isNonEnvSecretRef(trimmed)) return null
        return trimmed
    }

    /**
     * Asal `_expand_env_vars`: string values me `${VAR}` aur
     * `${env:VAR}` kholo. Na mile toh placeholder vaise ka vaisa
     * rehta hai (asal vyavhaar); keys aur ghair-string nahi chhoote.
     * [lookup] env naam -> value deta hai (null = set nahi).
     */
    fun expandEnvVars(element: JsonElement, lookup: (String) -> String?): JsonElement =
        when (element) {
            is JsonPrimitive -> {
                if (!element.isString) {
                    element
                } else {
                    JsonPrimitive(
                        envRefRegex.replace(element.content) { m ->
                            val name = envRefVarName(m.groupValues[1])
                            if (name == null) {
                                m.value
                            } else {
                                lookup(name) ?: m.value
                            }
                        }
                    )
                }
            }
            is JsonObject -> {
                val out = LinkedHashMap<String, JsonElement>()
                for ((k, v) in element) out[k] = expandEnvVars(v, lookup)
                JsonObject(out)
            }
            is JsonArray -> JsonArray(element.map { expandEnvVars(it, lookup) })
            else -> element
        }

    // ---------------------------------------------------------------
    // Canonicalization (load/save ka ekmatra chokepoint)
    // ---------------------------------------------------------------

    /** Asal `coerce_provider_id`: provider pehchan hamesha string hoti hai. */
    fun coerceProviderId(value: JsonElement?): String = when (value) {
        null, JsonNull -> ""
        is JsonPrimitive -> when {
            value.isString -> value.content.trim()
            value.booleanOrNull != null -> if (value.booleanOrNull == true) "True" else "False"
            else -> value.content.trim()
        }
        else -> value.toString().trim()
    }

    /**
     * Asal `split_model_config_default`: `model.default`/`model.model`
     * -> (model, provider); dict value apne provider ke saath joda
     * banta hai.
     */
    fun splitModelConfigDefault(rawDefault: JsonElement?): Pair<String, String> {
        if (rawDefault is JsonObject) {
            val provider = coerceProviderId(rawDefault["provider"])
            val model = rawDefault["model"] ?: rawDefault["default"]
            return coerceScalarText(model) to provider
        }
        return coerceScalarText(rawDefault) to ""
    }

    private fun coerceScalarText(value: JsonElement?): String = when (value) {
        null, JsonNull -> ""
        is JsonPrimitive -> value.content.trim()
        else -> ""
    }

    /** Asal `_canonicalize_config`: pehle max_turns ki jagah, phir model section ki safai. */
    fun canonicalizeConfig(config: JsonObject): JsonObject =
        normalizeRootModelKeys(normalizeMaxTurnsConfig(config))

    /** Asal `_normalize_max_turns_config`: root `max_turns` -> `agent.max_turns` (agent wala jeet-ta hai). */
    fun normalizeMaxTurnsConfig(config: JsonObject): JsonObject {
        val out = LinkedHashMap(config)
        val agentCfg = LinkedHashMap((config["agent"] as? JsonObject) ?: emptyMap())
        if (config.containsKey("max_turns") && !agentCfg.containsKey("max_turns")) {
            agentCfg["max_turns"] = config["max_turns"] ?: JsonNull
        }
        if (agentCfg.isNotEmpty() || config.containsKey("agent")) {
            out["agent"] = JsonObject(agentCfg)
        }
        out.remove("max_turns")
        return JsonObject(out)
    }

    /**
     * Asal `_normalize_root_model_keys`: `model` section ki safai —
     * root-level provider/base_url/context_length `model` ke neeche
     * (sirf jab model wala khaali ho), `api_base` -> `base_url`
     * upnaam, dict-wale default/model/name chapte (flatten), aur
     * model id ki pehchan `model.default` par (precedence:
     * default > model > name; saaf `default` kabhi nahi harta).
     */
    fun normalizeRootModelKeys(config: JsonObject): JsonObject {
        val modelIn = config["model"]
        val modelProvider =
            if (modelIn is JsonObject) modelIn["provider"] else null
        val needsModelWork = (modelProvider != null && modelProvider.stringOrNull() == null) ||
            (modelIn is JsonObject && (
                truthy(modelIn["api_base"]) || truthy(modelIn["model"]) || truthy(modelIn["name"]) ||
                    listOf("default", "model", "name").any { modelIn[it] is JsonObject }
                ))
        val hasRoot = listOf("provider", "base_url", "context_length", "api_base")
            .any { truthy(config[it]) }
        if (!hasRoot && !needsModelWork) return config

        val out = LinkedHashMap(config)
        val model = LinkedHashMap<String, JsonElement>()
        when {
            modelIn is JsonObject -> model.putAll(modelIn)
            truthy(modelIn) -> model["default"] = modelIn ?: JsonNull
        }

        // {provider: p, model: m} chapta karo — andar wala provider
        // jeet-ta hai, par saaf rakhe hue ke upar kabhi nahi
        // ("auto" merged default ke upar jeet-ta hai).
        for (key in listOf("default", "model", "name")) {
            val v = model[key]
            if (v is JsonObject) {
                val nestedModel = v["model"] ?: v["default"]
                val nestedProvider = coerceProviderId(v["provider"])
                model[key] = JsonPrimitive(coerceScalarText(nestedModel))
                if (nestedProvider.isNotEmpty()) {
                    val outerProvider = coerceProviderId(model["provider"])
                    if (outerProvider.isEmpty() || outerProvider == "auto") {
                        model["provider"] = JsonPrimitive(nestedProvider)
                    }
                }
            }
        }

        for (key in listOf("provider", "base_url", "context_length")) {
            val rootVal = out[key]
            if (truthy(rootVal) && !truthy(model[key])) {
                model[key] = rootVal ?: JsonNull
            }
            out.remove(key)
        }

        // Provider pehchan string hi hoti hai (bina-quote wala YAML
        // `provider: 2` int ban jata tha aur readers crash hote the).
        if (model.containsKey("provider") && model["provider"] != JsonNull) {
            model["provider"] = JsonPrimitive(coerceProviderId(model["provider"]))
        }

        for (aliasVal in listOf(out["api_base"], model["api_base"])) {
            if (truthy(aliasVal) && !truthy(model["base_url"])) {
                model["base_url"] = aliasVal ?: JsonNull
            }
        }
        out.remove("api_base")
        model.remove("api_base")

        // model/name aakhri upnaam (usi kram me), phir gir jate hain.
        val alias = if (truthy(model["model"])) model["model"] else model["name"]
        if (!truthy(model["default"]) && truthy(alias)) {
            model["default"] = alias ?: JsonNull
        }
        if (truthy(model["default"])) {
            model.remove("model")
            model.remove("name")
        }

        out["model"] = JsonObject(model)
        return JsonObject(out)
    }

    // ---------------------------------------------------------------
    // Turn limit
    // ---------------------------------------------------------------

    /** Asal `TURN_LIMIT_UNLIMITED` (sys.maxsize ka roop). */
    const val TURN_LIMIT_UNLIMITED: Long = Long.MAX_VALUE

    private val unlimitedSpellings = setOf(
        "none", "null", "unlimited", "infinite", "infinity", "inf", "∞", "-1", "0"
    )

    /**
     * Asal `resolve_turn_limit`: raw `agent.max_turns` -> int cap
     * (hamesha >= 1 ya UNLIMITED). Bool kabhi 1/0 nahi banta;
     * kharab value default par girti hai, crash kabhi nahi.
     */
    fun resolveTurnLimit(raw: JsonElement?, default: Long = TURN_LIMIT_UNLIMITED): Long {
        when (raw) {
            null, JsonNull -> return default
            is JsonPrimitive -> {
                if (raw.booleanOrNull != null) return default
                if (raw.isString) {
                    val s = raw.content.trim().lowercase()
                    if (s.isEmpty()) return default
                    if (s in unlimitedSpellings) return TURN_LIMIT_UNLIMITED
                    val n = parsePythonInt(s) ?: parsePythonFloatAsInt(s) ?: return default
                    return if (n <= 0) TURN_LIMIT_UNLIMITED else n
                }
                val d = raw.doubleOrNull ?: return default
                val n = d.toLong()
                return if (n <= 0) TURN_LIMIT_UNLIMITED else n
            }
            else -> return default
        }
    }

    /** Python `int(s)`: whitespace/underscore/sign chalte hain. */
    fun parsePythonInt(s: String): Long? {
        val t = s.trim()
        if (!Regex("""^[+-]?\d(_?\d)*$""").matches(t)) return null
        return t.replace("_", "").toLongOrNull()
    }

    private fun parsePythonFloatAsInt(s: String): Long? {
        val d = s.toDoubleOrNull() ?: return null
        if (!d.isFinite()) return null
        return d.toLong()
    }
}
