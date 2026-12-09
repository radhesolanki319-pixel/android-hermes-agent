package com.hermes.agent.i18n

/**
 * Bhasha ki pehchan — PARITY_LIST §4 (asal
 * `agent/i18n_languages.py` ka Kotlin roop): bundled locales
 * ke endonym (apni bhasha me naam) aur script ki disha (RTL),
 * aur picker ki soochi.
 *
 * Ek hi table; asal me `apps/shared/src/i18n.ts` ke
 * `LOCALE_ENDONYMS` / `RTL_LOCALES` ko un ids par isse milna
 * chahiye jo dono taraf bundled hain. Pack-only bhashayein
 * apna endonym/rtl pack darj se leti hain
 * (`PluginContext.registerLocale(endonym, rtl)`) aur na mile
 * toh bare id par girti hain.
 */

/** Ek picker pankti — asal `LanguageOption` TypedDict ka roop. */
data class LanguageOption(
    val id: String,
    val endonym: String,
    val rtl: Boolean,
    val source: String
)

/**
 * Plugin manifest ke `locale_metadata` ki ek entry — asal
 * `plugins_manifest.py` ke mapping roop `{id: pl, endonym:
 * Polski, rtl: false}` ka Kotlin roop.
 */
data class LocaleMetadata(
    val endonym: String? = null,
    val rtl: Boolean = false
)

object I18nLanguages {

    /** Asal `BUNDLED_SOURCE`. */
    const val BUNDLED_SOURCE: String = "bundled"

    /** Asal `OVERLAY_SOURCE`. */
    const val OVERLAY_SOURCE: String = "overlay"

    /**
     * Asal `BUNDLED_LANGUAGE_INFO`: id -> (endonym, rtl).
     * Id ke kram me rakha hai; `en` ko [languageOptions]
     * hamesha pehle rakhta hai.
     */
    val BUNDLED_LANGUAGE_INFO: Map<String, Pair<String, Boolean>> = linkedMapOf(
        "af" to Pair("Afrikaans", false),
        "ar" to Pair("العربية", true),
        "de" to Pair("Deutsch", false),
        "en" to Pair("English", false),
        "es" to Pair("Español", false),
        "fr" to Pair("Français", false),
        "ga" to Pair("Gaeilge", false),
        "hu" to Pair("Magyar", false),
        "it" to Pair("Italiano", false),
        "ja" to Pair("日本語", false),
        "ko" to Pair("한국어", false),
        "pt" to Pair("Português", false),
        "ru" to Pair("Русский", false),
        "tr" to Pair("Türkçe", false),
        "uk" to Pair("Українська", false),
        "zh" to Pair("简体中文", false),
        "zh-hant" to Pair("繁體中文", false)
    )

    /**
     * Asal `describe_language`: ek picker pankti. Endonym/rtl
     * ki prathmikta: bundled table -> pack metadata -> bare
     * id / LTR. `source` us sabse upar wali parat ka naam hai
     * jo bhasha deti hai (`plugin:<name>` > `overlay` >
     * `bundled`) taaki picker bata sake bhasha aayi kaha se.
     */
    fun describeLanguage(
        lang: String,
        pack: I18nLayers.PackInfo?,
        overlay: Boolean
    ): LanguageOption {
        val bundled = BUNDLED_LANGUAGE_INFO[lang]
        val endonym: String
        val rtl: Boolean
        if (bundled != null) {
            endonym = bundled.first
            rtl = bundled.second
        } else {
            endonym = pack?.endonym ?: lang
            rtl = pack?.rtl ?: false
        }
        val source = when {
            pack != null -> pack.source.ifEmpty { "plugin" }
            overlay && bundled == null -> OVERLAY_SOURCE
            else -> BUNDLED_SOURCE
        }
        return LanguageOption(lang, endonym, rtl, source)
    }

    /**
     * Asal `language_options`: har supported bhasha ke liye
     * `[{id, endonym, rtl, source}, ...]`, `en` pehle phir id
     * ke kram me — woh soochi jo `i18n.languages` deta hai aur
     * har switcher dikhata hai (sirf endonym, koi jhande nahi).
     * [i18n] maujooda profile home ke hisaab se overlay/pack
     * paratein deta hai.
     */
    fun languageOptions(i18n: I18n): List<LanguageOption> {
        val home = i18n.currentHome()
        val overlayLangs = I18nLayers.overlayLanguages(home)
        return i18n.supportedLanguages(home).map { lang ->
            describeLanguage(
                lang,
                pack = I18nLayers.packInfo(lang),
                overlay = lang in overlayLangs
            )
        }
    }
}
