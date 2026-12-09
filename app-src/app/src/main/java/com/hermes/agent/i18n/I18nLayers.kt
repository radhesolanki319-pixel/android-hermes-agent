package com.hermes.agent.i18n

import android.util.Log
import java.io.File

/**
 * i18n ki paratein (layers) — PARITY_LIST §4 (asal
 * `agent/i18n_layers.py` ka Kotlin roop).
 *
 * Bundled `locales/` ped ke upar do paratein:
 * - **packs** — plugins `PluginContext.registerLocale` se darj
 *   karte hain (baad wala darj pehle wale ko key-by-key
 *   dabata hai);
 * - **overlay** — maujooda profile home ka
 *   `<home>/locales/<lang>[.<surface>].yaml` (user ki apni
 *   badlaav wali parat).
 *
 * Har parat ek flat `{dotted.key: text}` mapping hai aur
 * AADHI ho sakti hai — sirf woh keys jo woh badalti hai.
 * Asal module ki tarah yeh state process-bhar ki hai (module
 * globals ka roop); merged views cache hote hain aur
 * [clearCache] (jo `I18n.resetLanguageCache` bulata hai) unhe
 * girayega. Pack badlaav par [facadeResetHook] se facade ke
 * caches bhi girte hain — asal `_reset_facade()` wahi karta
 * hai.
 */
object I18nLayers {

    private const val TAG = "I18nLayers"

    /** Asal `CORE_SURFACE`. */
    const val CORE_SURFACE: String = "core"

    /** Asal `SURFACES`. */
    val SURFACES: List<String> = listOf(CORE_SURFACE, "tui", "desktop")

    // `en`, `zh-hant`, `pt-br`, `sr-latn-rs`: chhota language
    // subtag + optional region/script hisse (asal regex hu-ba-hu).
    private val LANGUAGE_ID_RE = Regex("^[a-z]{2,3}(-[a-z0-9]{2,8})*$")

    // `pl.yaml` -> (pl, core); `pl.tui.yaml` -> (pl, tui).
    private val LOCALE_FILE_RE =
        Regex("^([a-z]{2,3}(?:-[a-z0-9]{2,8})*)(?:\\.([a-z]+))?\\.ya?ml$")

    /**
     * Asal `normalize_language_id`: canonical shakal —
     * lowercase, `_` -> `-`, kinare ki whitespace gayi.
     * String na ho toh "".
     */
    fun normalizeLanguageId(value: Any?): String {
        return if (value is String) {
            value.trim().lowercase().replace('_', '-')
        } else {
            ""
        }
    }

    /** Asal `is_language_id`. */
    fun isLanguageId(value: Any?): Boolean {
        return LANGUAGE_ID_RE.matches(normalizeLanguageId(value))
    }

    // ---------------------------------------------------------------
    // Parsing seam (asal parse_locale_file / load_locale_source)
    // ---------------------------------------------------------------

    /**
     * Asal `parse_locale_file` ka sakht roop: ek locale YAML
     * file ko flat catalog me badlo. Kharab/apadh file par
     * exception (asal raise karta hai).
     */
    fun parseLocaleFile(path: File): Map<String, String> {
        val text = path.readText(Charsets.UTF_8)
        val data = LocaleYaml.parse(text)
        return LocaleYaml.flatten(data)
    }

    /**
     * Asal `load_locale_source`: `registerLocale` ka input ->
     * flat catalog. Mapping (nested ya flat) flatten hota hai;
     * [File] parse hota hai; kuch aur ho toh
     * [IllegalArgumentException] (asal TypeError).
     */
    fun loadLocaleSource(source: Any?): Map<String, String> {
        return when (source) {
            is Map<*, *> -> LocaleYaml.flatten(source)
            is File -> parseLocaleFile(source)
            is String -> parseLocaleFile(File(source))
            else -> throw IllegalArgumentException(
                "locale source must be a mapping or a path to a YAML file, " +
                    "got ${source?.let { it::class.simpleName } ?: "null"}"
            )
        }
    }

    /** Ek locales dir ki scan entry (asal scan_locale_dir ki tuple). */
    data class LocaleFileEntry(val lang: String, val surface: String, val path: File)

    /**
     * Asal `scan_locale_dir`: directory ke neeche har
     * `<lang>[.<surface>].yaml` ke liye (lang, surface, path),
     * sorted; directory na ho toh khaali. Agyaat surface wali
     * file warning ke saath chhodi jaati hai (asal bhi wahi
     * karta hai — `pl.tiu.yaml` jaisi typo dikhni chahiye).
     */
    fun scanLocaleDir(directory: File): List<LocaleFileEntry> {
        if (!directory.isDirectory) return emptyList()
        val files = directory.listFiles() ?: return emptyList()
        val found = ArrayList<LocaleFileEntry>()
        for (path in files.sortedBy { it.name }) {
            val match = LOCALE_FILE_RE.matchEntire(path.name) ?: continue
            if (!path.isFile) continue
            val surface = match.groupValues[2].ifEmpty { CORE_SURFACE }
            if (surface !in SURFACES) {
                Log.w(
                    TAG,
                    "Ignoring locale file $path: unknown surface '$surface' " +
                        "(expected one of ${SURFACES.joinToString(", ")})"
                )
                continue
            }
            found.add(LocaleFileEntry(match.groupValues[1], surface, path))
        }
        return found
    }

    // ---------------------------------------------------------------
    // Plugin packs (asal packs wala hissa)
    // ---------------------------------------------------------------

    /**
     * Ek darj pack parat — asal `PackEntry`. [token] darj ka
     * kram hai; baad wala jeet-ta hai.
     */
    data class PackEntry(
        val lang: String,
        val surface: String,
        val messages: Map<String, String>,
        val source: String,
        val endonym: String? = null,
        val rtl: Boolean = false,
        val token: Int = 0
    )

    /** Pack ki pehchan jaankari (asal `pack_info` ki dict ka roop). */
    data class PackInfo(val endonym: String?, val rtl: Boolean, val source: String)

    private val lock = Any()
    private val packs = ArrayList<PackEntry>()
    private var nextToken = 1
    private val packCache = HashMap<Pair<String, String>, Map<String, String>>()
    private val overlayCache = HashMap<Triple<String, String, String>, Map<String, String>>()
    private val overlayLanguagesCache = HashMap<String, Set<String>>()

    /**
     * Pack badlaav par facade ke caches girane wala hook —
     * asal `_reset_facade()` (jo `agent.i18n.reset_language_cache`
     * bulata hai). HermesApp ise apne [I18n] instance se
     * baandhta hai; hook na bandha ho toh layers ke apne caches
     * har pack badlaav par waise bhi saaf hote hain aur facade
     * apne cache key me [packGeneration] rakhta hai.
     */
    @Volatile
    var facadeResetHook: (() -> Unit)? = null

    /**
     * Pack badlaav ki ginati — facade apne merged-catalog
     * cache ki key me ise rakhta hai taaki purani nakal kabhi
     * nayi parat ko na chhupaye.
     */
    @Volatile
    var packGeneration: Int = 0
        private set

    private fun resetFacade() {
        facadeResetHook?.invoke()
    }

    /**
     * Asal `register_pack`: `(lang, surface)` ke liye ek pack
     * parat jodo; baad ke darj key-by-key pehlo ko dabate hain.
     *
     * @throws IllegalArgumentException kharab id ya surface par
     * (asal ValueError).
     */
    fun registerPack(
        lang: String,
        surface: String,
        messages: Map<String, String>,
        source: String,
        endonym: String? = null,
        rtl: Boolean = false
    ): PackEntry {
        val langId = normalizeLanguageId(lang)
        if (!isLanguageId(langId)) {
            throw IllegalArgumentException(
                "invalid language id '$lang' (expected e.g. 'pl', 'pt-br', 'zh-hant')"
            )
        }
        if (surface !in SURFACES) {
            throw IllegalArgumentException(
                "unknown locale surface '$surface' (expected one of ${SURFACES.joinToString(", ")})"
            )
        }
        val entry: PackEntry
        synchronized(lock) {
            entry = PackEntry(
                lang = langId,
                surface = surface,
                messages = LinkedHashMap(messages),
                source = source,
                endonym = endonym?.takeIf { it.isNotEmpty() },
                rtl = rtl,
                token = nextToken++
            )
            packs.add(entry)
            packGeneration++
        }
        resetFacade()
        Log.d(TAG, "i18n pack registered: $langId/$surface from $source (${entry.messages.size} keys)")
        return entry
    }

    /** Asal `unregister_pack`: ek darj hatao; pehle gaya ho toh false. */
    fun unregisterPack(entry: PackEntry): Boolean {
        val removed: Boolean
        synchronized(lock) {
            removed = packs.remove(entry)
            if (removed) packGeneration++
        }
        if (removed) resetFacade()
        return removed
    }

    /**
     * Asal `pack_layer`: `(lang, surface)` ke merged pack
     * messages, darj kram me (baad wala jeet-ta hai); cached.
     */
    fun packLayer(lang: String, surface: String = CORE_SURFACE): Map<String, String> {
        val key = Pair(lang, surface)
        synchronized(lock) {
            val cached = packCache[key]
            if (cached != null) return cached
            val merged = LinkedHashMap<String, String>()
            for (entry in packs) {
                if (entry.lang == lang && entry.surface == surface) {
                    merged.putAll(entry.messages)
                }
            }
            packCache[key] = merged
            return merged
        }
    }

    /** Asal `pack_languages`. */
    fun packLanguages(): Set<String> {
        synchronized(lock) {
            return packs.map { it.lang }.toSet()
        }
    }

    /**
     * Asal `pack_info`: *lang* ke sabse naye pack darj ki
     * `{endonym, rtl, source}` (koi pack na ho toh null).
     * endonym/rtl sabse naye us darj se aate hain jisne woh
     * ghoshit kiye hon (asal ka hu-ba-hu niyam).
     */
    fun packInfo(lang: String): PackInfo? {
        val entries: List<PackEntry>
        synchronized(lock) {
            entries = packs.filter { it.lang == lang }
        }
        if (entries.isEmpty()) return null
        val endonym = entries.asReversed().firstOrNull { it.endonym != null }?.endonym
        val rtl = entries.asReversed().firstOrNull { it.endonym != null }?.rtl
            ?: entries.last().rtl
        return PackInfo(endonym, rtl, entries.last().source)
    }

    /** Asal `registered_packs`. */
    fun registeredPacks(): List<PackEntry> {
        synchronized(lock) {
            return ArrayList(packs)
        }
    }

    // ---------------------------------------------------------------
    // User overlay (asal overlay wala hissa)
    // ---------------------------------------------------------------

    /** Asal `overlay_dir`. */
    fun overlayDir(home: File): File = File(home, "locales")

    /**
     * Asal `overlay_layer`: `<home>/locales/<lang>[.<surface>].yaml`
     * flattened; file na ho ya kharab ho toh {} (log ke saath).
     * Per home cache — ek process kai profiles ko serve kare
     * toh overlays aapas me nahi milte.
     */
    fun overlayLayer(home: File, lang: String, surface: String = CORE_SURFACE): Map<String, String> {
        val key = Triple(home.path, lang, surface)
        synchronized(lock) {
            val cached = overlayCache[key]
            if (cached != null) return cached
        }
        val name = if (surface == CORE_SURFACE) "$lang.yaml" else "$lang.$surface.yaml"
        val path = File(overlayDir(home), name)
        var flat: Map<String, String> = emptyMap()
        if (path.isFile) {
            try {
                flat = parseLocaleFile(path)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load i18n overlay $path: ${e.message}")
                flat = emptyMap()
            }
        }
        synchronized(lock) {
            overlayCache[key] = flat
        }
        return flat
    }

    /** Asal `overlay_languages`: jin bhashao ki overlay file *home* me hai (koi bhi surface). */
    fun overlayLanguages(home: File): Set<String> {
        val key = home.path
        synchronized(lock) {
            val cached = overlayLanguagesCache[key]
            if (cached != null) return cached
        }
        val langs = scanLocaleDir(overlayDir(home)).map { it.lang }.toSet()
        synchronized(lock) {
            overlayLanguagesCache[key] = langs
        }
        return langs
    }

    /**
     * Asal `surface_catalog` (layers wala): ek surface ke liye
     * overlay + packs (packs jeet-te hain) — woh parat jo
     * `i18n.catalog` renderer ko bhejta hai, jo use apne bundled
     * catalog ke upar milata hai. Bundled Python locales isme
     * shaamil NAHI hain.
     */
    fun surfaceCatalog(home: File, lang: String, surface: String = CORE_SURFACE): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        merged.putAll(overlayLayer(home, lang, surface))
        merged.putAll(packLayer(lang, surface))
        return merged
    }

    /** Asal `layered_languages`: bundled ke upar kisi parat se aayi bhashayein. */
    fun layeredLanguages(home: File): Set<String> {
        return overlayLanguages(home) + packLanguages()
    }

    /** Asal `clear_cache`: merged views giraye (darj nahi). */
    fun clearCache() {
        synchronized(lock) {
            packCache.clear()
            overlayCache.clear()
            overlayLanguagesCache.clear()
        }
    }
}
