package com.hermes.agent.profiles

import android.content.Context
import com.hermes.agent.providers.ProviderConfigStore

/**
 * Profile ki prefs-based haalat ka clone — PARITY_LIST §4.
 *
 * Asal `create_profile --clone` file-based hisse ke saath
 * `config.yaml`, `.env` aur `SOUL.md` bhi copy karta hai
 * (`_CLONE_CONFIG_FILES`). Android par woh teenon
 * SharedPreferences me rehte hain:
 * - `config.yaml` → kendriya config tree (HermesConfig prefs)
 *   + provider chunav wali prefs (ProviderConfigStore),
 * - `.env`/`auth.json` (secrets) → ProviderKeyStore ki
 *   encrypted prefs (blobs waisi ki waisi copy hoti hain —
 *   Keystore alias app-bhar ek hi hai, isliye doosri prefs
 *   file me rakha blob bhi khul jata hai; koi key kabhi
 *   decrypt karke dobara nahi likhi jaati),
 * - `SOUL.md` → PersonaStore ki prefs (soulText usi me hai).
 *
 * Isiliye clone = chaaron prefs files ki entries ki nakal.
 * Sessions, cron jobs aur goals **history** hain — asal clone
 * bhi inhe nahi leta (clone-all me bhi `state.db`/`sessions`/
 * `cron` excluded hain), isliye yaha bhi nahi liye jaate.
 * Credential pool ka haal (cooldown) bhi runtime state hai —
 * woh bhi clone nahi hota.
 *
 * Saari nakal sirf banne ke samay hoti hai; uske baad dono
 * profiles alag dweep hain (asal ki tarah, koi link nahi).
 */
object ProfileStateCloner {

    /**
     * Source profile ki prefs-haalat target profile me copy
     * karo. Target ki maujooda entries pehle saaf hoti hain
     * (naya profile aam taur par khaali hota hai; yeh sirf
     * dobara-chalane ko surakshit banata hai).
     */
    fun clonePrefsState(
        context: Context,
        registry: ProfileRegistry,
        sourceName: String,
        targetName: String
    ) {
        val source = registry.normalizeProfileName(sourceName)
        val target = registry.normalizeProfileName(targetName)
        if (source == target) return
        copyPrefs(
            context,
            registry.personaPrefsName(source),
            registry.personaPrefsName(target)
        )
        copyPrefs(
            context,
            registry.providerConfigPrefsName(source),
            registry.providerConfigPrefsName(target)
        )
        copyPrefs(
            context,
            registry.providerKeysPrefsName(source),
            registry.providerKeysPrefsName(target)
        )
        copyPrefs(
            context,
            registry.configPrefsName(source),
            registry.configPrefsName(target)
        )
    }

    /**
     * Bina clone wala naya profile bhi turant chale — asal
     * `_seed_model_config` ka roop: source (active) profile ka
     * **sirf model chunav** (provider + model) copy hota hai,
     * aur kuch nahi. Yeh copy hai, link nahi — baad me dono
     * profile apne-apne chunav badal sakte hain. Source par
     * chunav hi na ho toh kuch copy nahi hota (koi default
     * kabhi NAHI banta).
     */
    fun seedModelSelection(
        context: Context,
        registry: ProfileRegistry,
        sourceName: String,
        targetName: String
    ) {
        val source = registry.normalizeProfileName(sourceName)
        val target = registry.normalizeProfileName(targetName)
        if (source == target) return
        copyPrefs(
            context,
            registry.providerConfigPrefsName(source),
            registry.providerConfigPrefsName(target),
            onlyKeys = setOf(
                ProviderConfigStore.KEY_SELECTED_PROVIDER,
                ProviderConfigStore.KEY_SELECTED_MODEL
            ),
            clearTarget = false
        )
    }

    /** Ek prefs file ki entries doosri me — type ke saath. */
    private fun copyPrefs(
        context: Context,
        fromName: String,
        toName: String,
        onlyKeys: Set<String>? = null,
        clearTarget: Boolean = true
    ) {
        if (fromName == toName) return
        val from = context.getSharedPreferences(fromName, Context.MODE_PRIVATE)
        val entries = from.all
        val editor = context.getSharedPreferences(toName, Context.MODE_PRIVATE).edit()
        if (clearTarget) editor.clear()
        for ((key, value) in entries) {
            if (onlyKeys != null && key !in onlyKeys) continue
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Set<*> -> editor.putStringSet(
                    key,
                    value.filterIsInstance<String>().toSet()
                )
                else -> Unit // null/anjaan type — chhod do
            }
        }
        editor.apply()
    }
}
