package com.hermes.agent.providers

import android.content.Context
import android.content.SharedPreferences
import com.hermes.agent.gateway.KeystoreCrypto

/**
 * Provider API keys + provider chunav ka rakhwala — FINAL_PLAN Kadam 2 (§3b).
 *
 * - **Key sirf Android Keystore se**: har provider ki key AES-256-GCM se
 *   encrypt hokar private SharedPreferences me rakhi jati hai (wahi
 *   `KeystoreCrypto` helper jo server key bhi istemal karti hai, bas
 *   alias alag: "hermes_provider_keys").
 * - **Koi baked/hardcoded key nahi**: key sirf user dega (settings screen,
 *   Kadam 7). Key na ho toh `getApiKey` null deta hai — call bina key ke
 *   jayegi aur server mana karega. Asal freellmapi plugin ki baked
 *   fallback key yaha dafan hai.
 * - **User ki saved key kabhi reset nahi hoti**: key sirf tab badalti/
 *   mitti hai jab user khud settings se badle/mitaye. App update ya
 *   dobara khulne par wahi key wapas milti hai.
 *
 * Provider/model/baseUrl ka chunav (secret nahi) saaf SharedPreferences
 * me hai (`ProviderConfigStore`) — par **koi default chunav nahi**:
 * pehli baar sab khaali hota hai, user ko chunna hoga.
 */
class ProviderKeyStore(private val context: Context) {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** Wahi AES-256-GCM helper — server key se alag alias. */
    private val crypto = KeystoreCrypto(KEYSTORE_ALIAS)

    /**
     * Provider ki key rakho — user ke diye hue hisaab se.
     * Khaali key dene ka matlab key mitana hai.
     */
    @Synchronized
    fun setApiKey(providerId: String, apiKey: String) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        if (apiKey.isBlank()) {
            clearApiKey(id)
            return
        }
        val (ivB64, ctB64) = crypto.encrypt(apiKey.trim())
        prefs.edit()
            .putString(ivKey(id), ivB64)
            .putString(ctKey(id), ctB64)
            .apply()
    }

    /** Provider ki key lao — na ho ya kharab ho toh null (koi fallback nahi). */
    @Synchronized
    fun getApiKey(providerId: String): String? {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return null
        val ivB64 = prefs.getString(ivKey(id), null) ?: return null
        val ctB64 = prefs.getString(ctKey(id), null) ?: return null
        return crypto.decrypt(ivB64, ctB64)?.takeIf { it.isNotBlank() }
    }

    /** Kya is provider ki key rakhi hui hai (value dekhe bina)? */
    fun hasApiKey(providerId: String): Boolean = getApiKey(providerId) != null

    /** Provider ki key mitado — sirf user ke bole par. */
    @Synchronized
    fun clearApiKey(providerId: String) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        prefs.edit()
            .remove(ivKey(id))
            .remove(ctKey(id))
            .apply()
    }

    private fun ivKey(providerId: String) = "iv_$providerId"
    private fun ctKey(providerId: String) = "ct_$providerId"

    companion object {
        private const val PREFS_NAME = "hermes_provider_keys"
        private const val KEYSTORE_ALIAS = "hermes_provider_keys"
    }
}

/**
 * Provider chunav (secret nahi) — kaun sa provider, kaun sa model,
 * base URL override. Saaf prefs me, par **koi default nahi**:
 * pehli baar teeno null hote hain.
 */
class ProviderConfigStore(private val context: Context) {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** Chuna hua provider id (jaise "freellmapi") — na chuna ho toh null. */
    fun getSelectedProviderId(): String? =
        prefs.getString(KEY_SELECTED_PROVIDER, null)?.takeIf { it.isNotBlank() }

    fun setSelectedProviderId(providerId: String?) {
        prefs.edit().apply {
            if (providerId.isNullOrBlank()) remove(KEY_SELECTED_PROVIDER)
            else putString(KEY_SELECTED_PROVIDER, providerId.trim().lowercase())
        }.apply()
    }

    /** Chuna hua model (jaise "auto") — na chuna ho toh null. */
    fun getSelectedModel(): String? =
        prefs.getString(KEY_SELECTED_MODEL, null)?.takeIf { it.isNotBlank() }

    fun setSelectedModel(model: String?) {
        prefs.edit().apply {
            if (model.isNullOrBlank()) remove(KEY_SELECTED_MODEL)
            else putString(KEY_SELECTED_MODEL, model.trim())
        }.apply()
    }

    /**
     * Provider ka base URL override — user ne apna URL diya ho toh wahi,
     * warna null (phir profile ka `defaultBaseUrl` chalega).
     */
    fun getBaseUrlOverride(providerId: String): String? {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return null
        return prefs.getString(KEY_BASE_URL_PREFIX + id, null)?.takeIf { it.isNotBlank() }
    }

    fun setBaseUrlOverride(providerId: String, baseUrl: String?) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        prefs.edit().apply {
            if (baseUrl.isNullOrBlank()) remove(KEY_BASE_URL_PREFIX + id)
            else putString(KEY_BASE_URL_PREFIX + id, baseUrl.trim())
        }.apply()
    }

    /** Profile ke liye asal base URL: override ho toh wahi, warna default. */
    fun resolveBaseUrl(profile: ProviderProfile): String =
        getBaseUrlOverride(profile.id) ?: profile.defaultBaseUrl

    companion object {
        private const val PREFS_NAME = "hermes_provider_config"
        private const val KEY_SELECTED_PROVIDER = "selected_provider"
        private const val KEY_SELECTED_MODEL = "selected_model"
        private const val KEY_BASE_URL_PREFIX = "base_url_"
    }
}
