package com.hermes.agent.i18n

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Bundled catalog ka srot — asal `agent/i18n.py` ke
 * `_locales_dir()` / `_load_bundled` ka Android roop.
 * [load] ko catalog file ka base naam milta hai (`en`,
 * `zh-hant`, `en.tui` aadi — bina `.yaml` ke) aur woh raw
 * YAML text deta hai; file na ho toh null (loader use khaali
 * catalog maan kar aage badhta hai, asal bhi wahi karta hai).
 */
interface BundledCatalogSource {
    fun load(fileBaseName: String): String?
}

/**
 * Assets wala bundled srot: asal `locales/<lang>.yaml` aur
 * `locales/<lang>.<surface>.yaml` files app ke
 * `assets/locales/` me unhi naamo se rehti hain aur yaha se
 * padhi jaati hain.
 */
class AssetBundledCatalogSource(private val context: Context) : BundledCatalogSource {
    override fun load(fileBaseName: String): String? {
        return try {
            context.assets.open("locales/$fileBaseName.yaml")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Python ke `str(value!r)` jaisa chhota repr — sirf string ke
 * liye (config jaanch ke sandesh aur `t()` ke `!r` roop me
 * kaam aata hai).
 */
internal fun pythonStringRepr(value: String): String {
    val quote = if (value.contains('\'') && !value.contains('"')) '"' else '\''
    val sb = StringBuilder()
    sb.append(quote)
    for (c in value) {
        when (c) {
            '\\' -> sb.append("\\\\")
            quote -> sb.append('\\').append(c)
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> sb.append(c)
        }
    }
    sb.append(quote)
    return sb.toString()
}

/** `t()` ke format ki galti — asal Python ke KeyError/IndexError/ValueError ka roop. */
private class I18nFormatException(message: String) : Exception(message)

/**
 * Hermes i18n facade — PARITY_LIST §4 (asal `agent/i18n.py`
 * ka Kotlin roop).
 *
 * Catalogs flat dotted-key mappings hain jo paraton se
 * bante hain, upar se neeche:
 * 1. plugin language packs (`PluginContext.registerLocale`;
 *    baad wala darj jeet-ta hai) — [I18nLayers]
 * 2. user overlay `<profile-home>/locales/<lang>.yaml`
 * 3. bundled `locales/<lang>.yaml` (assets)
 * 4. `en` ke liye wahi kataar
 * 5. bare key
 *
 * Har parat aadhi ho sakti hai. Bhasha resolution: spasht
 * `lang=` > `HERMES_LANGUAGE` > `display.language` > `en`;
 * jo id koi parat deti hai woh manzoor hai, isliye pack-only
 * bhasha (`pl`) pack load hote hi chalti hai. `t()` garam
 * raasta hai: har `(home, lang)` ke liye ek cached merged
 * dict, [resetLanguageCache] se girta hai (har pack darj bhi
 * wahi bulata hai).
 *
 * Android roop ke bandhan (asal se jaan-boojh kar):
 * - `HERMES_LANGUAGE` asal me per-profile secret scope se
 *   aata hai; Android par ek hi profile process chalta hai,
 *   isliye [envLanguageProvider] seedha env deta hai
 *   (default `System.getenv` — Android par aam taur par null,
 *   toh resolution config par girta hai, bilkul asal ke
 *   default-profile vyavhaar jaisa).
 * - Bundled catalogs [BundledCatalogSource] se aate hain
 *   (assets); `HERMES_BUNDLED_LOCALES` override ka roop
 *   [bundledOverrideDir] hai — woh dir maujood ho toh wahi
 *   se padho, warna chetaavni ke saath assets par giro (asal
 *   bhi wahi karta hai).
 * - `display.language` [configLanguageProvider] se aata hai
 *   (HermesApp use HermesConfig se baandhta hai) — asal
 *   `_config_language_cached` ki tarah per-home cache hota
 *   hai.
 */
class I18n(
    private val homeProvider: () -> File,
    private val bundledSource: BundledCatalogSource,
    private val bundledOverrideDir: File? = null,
    private val configLanguageProvider: () -> String? = { null },
    private val envLanguageProvider: () -> String? = {
        System.getenv("HERMES_LANGUAGE")
    }
) {

    companion object {
        private const val TAG = "I18n"

        /** Asal `DEFAULT_LANGUAGE`. */
        const val DEFAULT_LANGUAGE: String = "en"

        /**
         * Asal `SUPPORTED_LANGUAGES` — bundled catalogs ki
         * soochi (compat: parity jaanch ispar ghoomti hai).
         * Live set (overlay + packs samet) [supportedLanguages]
         * hai.
         */
        val SUPPORTED_LANGUAGES: List<String> = listOf(
            "en", "zh", "zh-hant", "ja", "de", "es", "fr", "tr", "uk",
            "af", "ko", "it", "ga", "pt", "ru", "hu", "ar"
        )

        /**
         * Asal `_LANGUAGE_ALIASES` — taaki "chinese" / "zh-CN"
         * / "jp" sahi catalog par pahunche, chup-chaap English
         * par na gire. Bare "chinese" Simplified par jaata
         * hai; Taiwan/HK/Macau tags alag Traditional catalog
         * par. pt-br pt catalog baant-ta hai jab tak koi pack
         * asal pt-br na de (diya gaya id hamesha alias par
         * jeet-ta hai).
         */
        val LANGUAGE_ALIASES: Map<String, String> = mapOf(
            "english" to "en", "en-us" to "en", "en-gb" to "en",
            "chinese" to "zh", "mandarin" to "zh", "zh-cn" to "zh",
            "zh-hans" to "zh", "zh-sg" to "zh",
            "traditional-chinese" to "zh-hant", "traditional_chinese" to "zh-hant",
            "zh-tw" to "zh-hant", "zh-hk" to "zh-hant", "zh-mo" to "zh-hant",
            "japanese" to "ja", "jp" to "ja", "ja-jp" to "ja",
            "german" to "de", "deutsch" to "de", "de-de" to "de", "de-at" to "de", "de-ch" to "de",
            "spanish" to "es", "español" to "es", "espanol" to "es",
            "es-es" to "es", "es-mx" to "es", "es-ar" to "es",
            "french" to "fr", "français" to "fr", "france" to "fr",
            "fr-fr" to "fr", "fr-be" to "fr", "fr-ca" to "fr", "fr-ch" to "fr",
            "ukrainian" to "uk", "ukrainisch" to "uk", "українська" to "uk",
            "uk-ua" to "uk", "ua" to "uk",
            "turkish" to "tr", "türkçe" to "tr", "tr-tr" to "tr",
            "afrikaans" to "af", "af-za" to "af",
            "korean" to "ko", "한국어" to "ko", "ko-kr" to "ko",
            "italian" to "it", "italiano" to "it", "it-it" to "it", "it-ch" to "it",
            "irish" to "ga", "gaeilge" to "ga", "ga-ie" to "ga",
            "portuguese" to "pt", "português" to "pt", "portugues" to "pt",
            "pt-pt" to "pt", "pt-br" to "pt", "brazilian" to "pt", "brasileiro" to "pt",
            "russian" to "ru", "русский" to "ru", "ru-ru" to "ru",
            "hungarian" to "hu", "magyar" to "hu", "hu-hu" to "hu",
            "arabic" to "ar", "العربية" to "ar",
            "ar-sa" to "ar", "ar-eg" to "ar", "ar-ae" to "ar", "ar-ma" to "ar", "ar-dz" to "ar"
        )
    }

    private val lock = Any()
    private val catalogCache = HashMap<Triple<String, String, Int>, Map<String, String>>()
    private val supportedCache = HashMap<Pair<String, Int>, List<String>>()
    private val configLanguageCache = HashMap<String, String?>()

    /** Maujooda profile home (asal `_current_home()`). */
    fun currentHome(): File = homeProvider()

    // ---------------------------------------------------------------
    // Bhasha resolution (asal supported_languages / resolve_language_id)
    // ---------------------------------------------------------------

    /**
     * Asal `supported_languages`: har bhasha jo koi parat
     * maujooda profile home ke liye deti hai — bundled ∪ user
     * overlay ∪ plugin packs, `en` pehle phir sorted. Cached
     * (pack badlaav par [I18nLayers.packGeneration] key badal
     * deta hai; [resetLanguageCache] bhi girayega).
     */
    fun supportedLanguages(home: File? = null): List<String> {
        val resolvedHome = home ?: currentHome()
        val key = Pair(resolvedHome.path, I18nLayers.packGeneration)
        synchronized(lock) {
            val cached = supportedCache[key]
            if (cached != null) return cached
        }
        val langs = HashSet(SUPPORTED_LANGUAGES)
        langs.addAll(I18nLayers.layeredLanguages(resolvedHome))
        val result = ArrayList<String>()
        result.add(DEFAULT_LANGUAGE)
        result.addAll(langs.filter { it != DEFAULT_LANGUAGE }.sorted())
        synchronized(lock) {
            supportedCache[key] = result
        }
        return result
    }

    /**
     * Asal `resolve_language_id`: user ke diye value (code,
     * alias, regional tag) ka canonical supported id, ya null
     * jab koi parat use na deti ho — wahi jaanch jo
     * `hermes config set display.language` chalata hai.
     */
    fun resolveLanguageId(value: Any?, home: File? = null): String? {
        val key = I18nLayers.normalizeLanguageId(value)
        if (key.isEmpty()) return null
        val supported = supportedLanguages(home)
        if (key in supported) return key
        val alias = LANGUAGE_ALIASES[key]
        if (alias != null && alias in supported) return alias
        val base = key.split("-", limit = 2)[0]
        return if (base in supported) base else null
    }

    /** Asal `_normalize_lang`: value ko supported code par le jao, warna default. */
    fun normalizeLang(value: Any?, home: File? = null): String {
        return resolveLanguageId(value, home) ?: DEFAULT_LANGUAGE
    }

    // ---------------------------------------------------------------
    // Catalog loading (asal _load_bundled / _load_catalog)
    // ---------------------------------------------------------------

    /**
     * Asal `_load_bundled`: ek bundled locale YAML flattened
     * (kisi bhi galti par khaali dict — kabhi crash nahi).
     * [fileBaseName] `en` ya `en.tui` jaisa base naam hai.
     */
    private fun loadBundled(fileBaseName: String): Map<String, String> {
        val text: String?
        val override = bundledOverrideDir
        if (override != null && override.isDirectory) {
            val file = File(override, "$fileBaseName.yaml")
            text = if (file.isFile) {
                try {
                    file.readText(Charsets.UTF_8)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to load i18n catalog $file: ${e.message}")
                    return emptyMap()
                }
            } else {
                Log.d(TAG, "i18n catalog missing for $fileBaseName at $file")
                return emptyMap()
            }
        } else {
            if (override != null) {
                Log.w(
                    TAG,
                    "bundled locales override points to a non-directory path " +
                        "($override); falling back to bundled/source locale resolution"
                )
            }
            text = bundledSource.load(fileBaseName)
            if (text == null) {
                Log.d(TAG, "i18n catalog missing for $fileBaseName in bundled locales")
                return emptyMap()
            }
        }
        return try {
            LocaleYaml.flatten(LocaleYaml.parse(text))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load i18n catalog $fileBaseName: ${e.message}")
            emptyMap()
        }
    }

    /**
     * Asal `_load_catalog`: `lang` ka merged catalog `home`
     * me (packs > overlay > bundled); per (home, lang, pack
     * generation) cached.
     */
    private fun loadCatalog(lang: String, home: File): Map<String, String> {
        val key = Triple(home.path, lang, I18nLayers.packGeneration)
        synchronized(lock) {
            val cached = catalogCache[key]
            if (cached != null) return cached
        }
        val merged = LinkedHashMap<String, String>()
        merged.putAll(loadBundled(lang))
        merged.putAll(I18nLayers.overlayLayer(home, lang))
        merged.putAll(I18nLayers.packLayer(lang))
        synchronized(lock) {
            catalogCache[key] = merged
        }
        return merged
    }

    /**
     * Asal `surface_catalog`: ek surface ke liye
     * `i18n.catalog` jo deta hai — packs > overlay > bundled
     * `locales/<lang>.<surface>.yaml`. Core surface bundled
     * parat chhod-ta hai (asal renderer ke paas woh pehle se
     * hai); TUI sirf English catalog tree me rakhta hai,
     * isliye uski bundled translations
     * `locales/<lang>.tui.yaml` me yahi se jaati hain.
     */
    fun surfaceCatalog(
        lang: String,
        surface: String = I18nLayers.CORE_SURFACE
    ): Map<String, String> {
        val home = currentHome()
        val target = normalizeLang(lang, home)
        val merged = LinkedHashMap<String, String>()
        if (surface != I18nLayers.CORE_SURFACE) {
            merged.putAll(loadBundled("$target.$surface"))
        }
        merged.putAll(I18nLayers.surfaceCatalog(home, target, surface))
        return merged
    }

    // ---------------------------------------------------------------
    // Active language (asal _config_language / _resolve_language / get_language)
    // ---------------------------------------------------------------

    /**
     * Asal `_config_language_cached`: `display.language`
     * config se, per profile home ek baar padha (`t()` garam
     * raasta hai). Home ke hisaab se key hai taaki kai
     * profiles serve karne wala process pehle profile ki
     * bhasha baakiyo par na thop de.
     */
    private fun configLanguage(home: File): String? {
        val homeKey = home.path
        synchronized(lock) {
            if (configLanguageCache.containsKey(homeKey)) {
                return configLanguageCache[homeKey]
            }
        }
        val resolved: String? = try {
            val lang = configLanguageProvider()
            if (!lang.isNullOrEmpty()) normalizeLang(lang, home) else null
        } catch (e: Exception) {
            Log.d(TAG, "Could not read display.language from config: ${e.message}")
            null
        }
        synchronized(lock) {
            configLanguageCache[homeKey] = resolved
        }
        return resolved
    }

    /** Asal `_resolve_language`: env > config > default. */
    private fun resolveLanguage(home: File): String {
        val envLang: String? = try {
            envLanguageProvider()
        } catch (e: Exception) {
            null
        }
        return if (!envLang.isNullOrEmpty()) {
            normalizeLang(envLang, home)
        } else {
            configLanguage(home) ?: DEFAULT_LANGUAGE
        }
    }

    /**
     * Asal `get_language`: active bhasha env > config >
     * default kram me.
     */
    fun getLanguage(): String {
        return resolveLanguage(currentHome())
    }

    // ---------------------------------------------------------------
    // Cache reset (asal reset_language_cache)
    // ---------------------------------------------------------------

    /**
     * Asal `reset_language_cache`: cached language resolution,
     * merged catalogs aur har layer view giraye. Bulaya jaata
     * hai jab `display.language` badle (config change
     * listener), jab pack darj/hataya jaye (layers ka hook),
     * ya overlay file badli jaye.
     */
    fun resetLanguageCache() {
        synchronized(lock) {
            catalogCache.clear()
            supportedCache.clear()
            configLanguageCache.clear()
        }
        I18nLayers.clearCache()
    }

    // ---------------------------------------------------------------
    // t() (asal t)
    // ---------------------------------------------------------------

    /**
     * Asal `t`: ek dotted catalog key ko active (ya spasht
     * [lang]) bhasha me badlo. [formatArgs] Python ke
     * `str.format` kwargs ki tarah lage hain. English par
     * fallback, phir bare key; format ki galti par bina-format
     * wali string laut-ti hai.
     */
    fun t(
        key: String,
        lang: String? = null,
        formatArgs: Map<String, Any?> = emptyMap()
    ): String {
        val home = currentHome()
        val target = if (lang != null) normalizeLang(lang, home) else resolveLanguage(home)
        var value = loadCatalog(target, home)[key]
        if (value == null && target != DEFAULT_LANGUAGE) {
            value = loadCatalog(DEFAULT_LANGUAGE, home)[key]
        }
        if (value == null) {
            Log.d(TAG, "i18n miss: key='$key' lang='$target'")
            value = key
        }
        if (formatArgs.isEmpty()) return value
        return try {
            applyFormat(value, formatArgs)
        } catch (e: I18nFormatException) {
            Log.w(TAG, "i18n format failed for key='$key' lang='$target' kwargs=$formatArgs: ${e.message}")
            value
        }
    }

    /** Pair-vararg wala suvidha roop — [t] (Map wale) par hi jaata hai. */
    fun t(key: String, vararg formatArgs: Pair<String, Any?>): String {
        return t(key, null, mapOf(*formatArgs))
    }

    /** Pair-vararg wala suvidha roop (spasht bhasha ke saath). */
    fun t(key: String, lang: String?, vararg formatArgs: Pair<String, Any?>): String {
        return t(key, lang, mapOf(*formatArgs))
    }

    /** Asal `language_options` — [I18nLanguages.languageOptions] dekho. */
    fun languageOptions(): List<LanguageOption> {
        return I18nLanguages.languageOptions(this)
    }

    // ---------------------------------------------------------------
    // Python str.format ka chhota roop
    // ---------------------------------------------------------------

    /**
     * `str.format(**kwargs)` ka woh hissa jo catalogs asal me
     * istemaal karte hain: `{name}`, `{{`/`}}` escapes,
     * `!s`/`!r` conversion, aur aasan format specs (align +
     * width + precision, `d`/`f`/`s`/`%` types). Isse zyada
     * ki spec ya ghayab key par [I18nFormatException] — asal
     * bhi wahi par bina-format string lautata hai.
     */
    private fun applyFormat(template: String, args: Map<String, Any?>): String {
        val sb = StringBuilder()
        var i = 0
        while (i < template.length) {
            val c = template[i]
            when (c) {
                '{' -> {
                    if (i + 1 < template.length && template[i + 1] == '{') {
                        sb.append('{')
                        i += 2
                        continue
                    }
                    val close = template.indexOf('}', i + 1)
                    if (close < 0) {
                        throw I18nFormatException("Single '{' encountered in format string")
                    }
                    val field = template.substring(i + 1, close)
                    sb.append(formatField(field, args))
                    i = close + 1
                }
                '}' -> {
                    if (i + 1 < template.length && template[i + 1] == '}') {
                        sb.append('}')
                        i += 2
                        continue
                    }
                    throw I18nFormatException("Single '}' encountered in format string")
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString()
    }

    private fun formatField(field: String, args: Map<String, Any?>): String {
        // {name}, {name!conv}, {name:spec}, {name!conv:spec}
        var rest = field
        var spec: String? = null
        val colon = rest.indexOf(':')
        if (colon >= 0) {
            spec = rest.substring(colon + 1)
            rest = rest.substring(0, colon)
        }
        var conversion: Char? = null
        val bang = rest.indexOf('!')
        if (bang >= 0) {
            if (bang + 1 >= rest.length) {
                throw I18nFormatException("expected ':' after conversion type in field '$field'")
            }
            conversion = rest[bang + 1]
            rest = rest.substring(0, bang)
        }
        if (rest.isEmpty() || rest.all { it.isDigit() }) {
            // Auto/positional numbering kwargs se nahi bhar
            // sakta — asal bhi IndexError deta hai.
            throw I18nFormatException("positional field '{$field}' cannot be filled from keyword arguments")
        }
        if (rest.any { it == '.' || it == '[' }) {
            throw I18nFormatException("attribute/index access in field '{$field}' is not supported")
        }
        if (!args.containsKey(rest)) {
            throw I18nFormatException("missing format argument '$rest'")
        }
        var value: Any? = args[rest]
        when (conversion) {
            null, 's' -> Unit
            'r' -> value = if (value is String) pythonStringRepr(value) else pythonValueRepr(value)
            'a' -> value = if (value is String) pythonStringRepr(value) else pythonValueRepr(value)
            else -> throw I18nFormatException("unknown conversion '$conversion'")
        }
        return formatWithSpec(value, spec)
    }

    /** Python ke `repr()` ka aasan roop (sankhya/bool/null ke liye). */
    private fun pythonValueRepr(value: Any?): String {
        return when (value) {
            null -> "None"
            is Boolean -> if (value) "True" else "False"
            else -> value.toString()
        }
    }

    /** Bina format ke Python ki default text shakal. */
    private fun pythonStr(value: Any?): String {
        return when (value) {
            null -> "None"
            is Boolean -> if (value) "True" else "False"
            else -> value.toString()
        }
    }

    private fun formatWithSpec(value: Any?, spec: String?): String {
        if (spec.isNullOrEmpty()) return pythonStr(value)
        // [[fill]align][0][width][,][.precision][type]
        var i = 0
        var fill = ' '
        var align: Char? = null
        if (i + 1 < spec.length && spec[i + 1] in "<>=^") {
            fill = spec[i]
            align = spec[i + 1]
            i += 2
        } else if (i < spec.length && spec[i] in "<>=^") {
            align = spec[i]
            i++
        }
        var zeroPad = false
        if (i < spec.length && spec[i] == '0') {
            zeroPad = true
            i++
        }
        var width = 0
        val widthStart = i
        while (i < spec.length && spec[i].isDigit()) i++
        if (i > widthStart) width = spec.substring(widthStart, i).toInt()
        var grouping = false
        if (i < spec.length && spec[i] == ',') {
            grouping = true
            i++
        }
        var precision: Int? = null
        if (i < spec.length && spec[i] == '.') {
            i++
            val pStart = i
            while (i < spec.length && spec[i].isDigit()) i++
            if (i == pStart) throw I18nFormatException("bad format spec '$spec'")
            precision = spec.substring(pStart, i).toInt()
        }
        var type: Char? = null
        if (i < spec.length) {
            type = spec[i]
            i++
        }
        if (i != spec.length) {
            throw I18nFormatException("bad format spec '$spec'")
        }
        if (type != null && type !in listOf('s', 'd', 'f', '%')) {
            throw I18nFormatException("unsupported format type '$type' in spec '$spec'")
        }
        val isNumber = value is Number
        var body: String = when (type) {
            'd' -> {
                if (value !is Number) throw I18nFormatException("format 'd' needs a number")
                val long = value.toLong()
                if (grouping) groupThousands(long.toString()) else long.toString()
            }
            'f' -> {
                if (value !is Number) throw I18nFormatException("format 'f' needs a number")
                val p = precision ?: 6
                String.format(java.util.Locale.US, "%.${p}f", value.toDouble())
            }
            '%' -> {
                if (value !is Number) throw I18nFormatException("format '%' needs a number")
                val p = precision ?: 6
                String.format(java.util.Locale.US, "%.${p}f", value.toDouble() * 100.0) + "%"
            }
            's' -> {
                var s = pythonStr(value)
                if (precision != null && s.length > precision) s = s.substring(0, precision)
                s
            }
            else -> {
                var s = pythonStr(value)
                if (precision != null && !isNumber && s.length > precision) {
                    s = s.substring(0, precision)
                }
                if (grouping && value is Long) s = groupThousands(s)
                s
            }
        }
        if (zeroPad && isNumber && align == null) {
            align = '='
            fill = '0'
        }
        if (width > body.length) {
            val pad = width - body.length
            body = when (align ?: if (isNumber) '>' else '<') {
                '<' -> body + fill.toString().repeat(pad)
                '>' -> fill.toString().repeat(pad) + body
                '^' -> {
                    val left = pad / 2
                    val right = pad - left
                    fill.toString().repeat(left) + body + fill.toString().repeat(right)
                }
                '=' -> {
                    if (body.startsWith("-") || body.startsWith("+")) {
                        body.substring(0, 1) + fill.toString().repeat(pad) + body.substring(1)
                    } else {
                        fill.toString().repeat(pad) + body
                    }
                }
                else -> body
            }
        }
        return body
    }

    private fun groupThousands(digits: String): String {
        val negative = digits.startsWith("-")
        val core = if (negative) digits.substring(1) else digits
        val sb = StringBuilder()
        var count = 0
        for (idx in core.length - 1 downTo 0) {
            sb.append(core[idx])
            count++
            if (count == 3 && idx > 0) {
                sb.append(',')
                count = 0
            }
        }
        return (if (negative) "-" else "") + sb.reverse().toString()
    }
}
