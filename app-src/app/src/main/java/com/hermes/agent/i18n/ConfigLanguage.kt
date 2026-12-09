package com.hermes.agent.i18n

/**
 * `display.language` ki jaanch — PARITY_LIST §4 (asal
 * `hermes_cli/config_language.py` ka Kotlin roop).
 *
 * Manzoor set [I18n.supportedLanguages] hai: bundled
 * catalogs ∪ profile ki overlay dir ∪ har loaded plugin
 * language pack. Asal CLI isse pehle `discover_plugins()`
 * chalata hai taaki naye pack ki bhasha mana na ho; Android
 * par plugins app start par load hote hain (HermesApp ka
 * pluginRegistry), isliye yaha woh kadam alag se nahi hai —
 * par asal ki tarah jaanch se pehle [I18n.resetLanguageCache]
 * zaroor chalta hai taaki darj hue packs is jaanch ko dikhen.
 */
class ConfigLanguage(private val i18n: I18n) {

    companion object {
        /** Asal `DISPLAY_LANGUAGE_KEY`. */
        const val DISPLAY_LANGUAGE_KEY: String = "display.language"
    }

    /**
     * Asal `resolve_display_language`: *value* ka canonical
     * id (alias/region-sahishnu) ya null jab koi parat use
     * na deti ho.
     */
    fun resolveDisplayLanguage(value: String): String? {
        i18n.resetLanguageCache()
        return i18n.resolveLanguageId(value)
    }

    /**
     * Asal `display_language_error`: unsupported
     * `display.language` value ke liye user ko dikhne wala
     * inkaar, manzoor ho toh null. Auto-detect (khaali)
     * hamesha manzoor hai.
     */
    fun displayLanguageError(value: String): String? {
        if (value.isBlank()) return null
        if (resolveDisplayLanguage(value) != null) return null
        return "✗ Unknown language ${pythonStringRepr(value)} for $DISPLAY_LANGUAGE_KEY. " +
            "Available: ${i18n.supportedLanguages().joinToString(", ")}.\n" +
            "  Install a language pack plugin (hermes plugins install <pack>) " +
            "or drop <HERMES_HOME>/locales/<id>.yaml to add one."
    }
}
