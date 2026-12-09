package com.hermes.agent.providers

import android.content.Context
import android.content.SharedPreferences
import com.hermes.agent.config.HermesConfig
import com.hermes.agent.gateway.KeystoreCrypto
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * AWS key-pair credential (§1 Bedrock) — access key id + secret
 * (+ chaaho toh session token)। Yeh SECRET hai, isliye
 * [ProviderKeyStore] ke Keystore-encrypted hisse me JSON bankar
 * rehta hai; [ProviderConfigStore] (saaf prefs) me kabhi nahi।
 * Asal Python me yeh boto3 ke credential chain se aata hai
 * (env `AWS_ACCESS_KEY_ID` wagairah) — Android par chain hai
 * hi nahi, isliye user ka rakha hua pair hi ekmatra source hai।
 */
data class AwsCredentials(
    val accessKeyId: String,
    val secretAccessKey: String,
    val sessionToken: String? = null
)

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
class ProviderKeyStore(
    private val context: Context,
    private val prefsName: String = PREFS_NAME
) {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    }

    /** Wahi AES-256-GCM helper — server key se alag alias. */
    private val crypto = KeystoreCrypto(KEYSTORE_ALIAS)

    /** AWS pair ke JSON ke liye (sirf andar ka shape padhna/likhna)। */
    private val awsJson = Json { ignoreUnknownKeys = true }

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

    // ---------------------------------------------------------------
    // Credential pool ke liye kai keys (§1 — `agent/credential_pool*.py`)
    //
    // Upar wali pehli (primary) key slot 0 hai — purana vyavhaar bilkul
    // waisa hi. Uske aage ki keys alag "pool slots" me rakhi jati hain
    // (wahi encrypted prefs, wahi crypto). Rotation/cooldown ka dimag
    // `CredentialPool` me hai; yeh store sirf keys rakhta hai.
    // ---------------------------------------------------------------

    /** Pool ki extra keys (primary ke aage wali), slot ke order me. */
    @Synchronized
    fun getPoolKeys(providerId: String): List<String> {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return emptyList()
        val count = prefs.getInt(poolCountKey(id), 0)
        val out = ArrayList<String>(count)
        for (slot in 1..count) {
            val ivB64 = prefs.getString(poolIvKey(id, slot), null) ?: continue
            val ctB64 = prefs.getString(poolCtKey(id, slot), null) ?: continue
            val key = crypto.decrypt(ivB64, ctB64)?.takeIf { it.isNotBlank() } ?: continue
            out.add(key)
        }
        return out
    }

    /**
     * Provider ki saari keys — primary pehle, phir pool slots ke order
     * me. Ek hi value do jagah ho toh ek hi baar (asal pool bhi ek value
     * wali entries ko saath-saath exhausted maanta hai; yaha value hi
     * pehchan hai, isliye dohraana bekaar hai).
     */
    @Synchronized
    fun getAllApiKeys(providerId: String): List<String> {
        val out = LinkedHashSet<String>()
        getApiKey(providerId)?.let { out.add(it) }
        out.addAll(getPoolKeys(providerId))
        return out.toList()
    }

    /**
     * Pool me ek aur key jodo. Wahi value pehle se ho (primary ya kisi
     * slot me) toh kuch nahi hota aur false lautta hai. Khaali key bhi
     * nahi judti.
     */
    @Synchronized
    fun addPoolKey(providerId: String, apiKey: String): Boolean {
        val id = providerId.trim().lowercase()
        val key = apiKey.trim()
        if (id.isEmpty() || key.isEmpty()) return false
        if (getAllApiKeys(id).contains(key)) return false
        val slot = prefs.getInt(poolCountKey(id), 0) + 1
        val (ivB64, ctB64) = crypto.encrypt(key)
        prefs.edit()
            .putString(poolIvKey(id, slot), ivB64)
            .putString(poolCtKey(id, slot), ctB64)
            .putInt(poolCountKey(id), slot)
            .apply()
        return true
    }

    /**
     * Pool ki extra key hatao (value se pehchan kar). Primary key isse
     * NAHI hat-ti — woh sirf `clearApiKey`/`setApiKey` se badalti hai
     * (user ki saved key pool ki safai me kabhi gayab nahi hoti).
     * Slot beech se hate toh baaki slots ghisak kar band ho jate hain.
     */
    @Synchronized
    fun removePoolKey(providerId: String, apiKey: String): Boolean {
        val id = providerId.trim().lowercase()
        val key = apiKey.trim()
        if (id.isEmpty() || key.isEmpty()) return false
        val extras = getPoolKeys(id)
        val idx = extras.indexOf(key)
        if (idx < 0) return false
        val remaining = extras.toMutableList().apply { removeAt(idx) }
        val oldCount = prefs.getInt(poolCountKey(id), 0)
        val editor = prefs.edit()
        // Purane saare slots saaf karke bache hue dobara likho (band
        // ginati ke saath) — beech ka khaali slot rotation ko kabhi
        // adhoori list nahi deta.
        for (slot in 1..oldCount) {
            editor.remove(poolIvKey(id, slot)).remove(poolCtKey(id, slot))
        }
        remaining.forEachIndexed { i, value ->
            val (ivB64, ctB64) = crypto.encrypt(value)
            editor.putString(poolIvKey(id, i + 1), ivB64)
            editor.putString(poolCtKey(id, i + 1), ctB64)
        }
        editor.putInt(poolCountKey(id), remaining.size)
        editor.apply()
        return true
    }

    private fun ivKey(providerId: String) = "iv_$providerId"
    private fun ctKey(providerId: String) = "ct_$providerId"
    private fun poolCountKey(providerId: String) = "pool_count_$providerId"
    private fun poolIvKey(providerId: String, slot: Int) = "pool_iv_${providerId}_$slot"
    private fun poolCtKey(providerId: String, slot: Int) = "pool_ct_${providerId}_$slot"
    private fun awsIvKey(providerId: String) = "aws_iv_$providerId"
    private fun awsCtKey(providerId: String) = "aws_ct_$providerId"

    // ---------------------------------------------------------------
    // AWS key-pair (§1 Bedrock) — Keystore-encrypted JSON
    //
    // Provider ki aam key se alag rakha jata hai: Bedrock par
    // aam key Bedrock API key (bearer token) ka slot hai, aur
    // SigV4 ke liye chahiye wala pair is alag jagah rehta hai।
    // Dono user hi rakhta hai; kuch bhi baked/reset nahi hota।
    // ---------------------------------------------------------------

    /** AWS pair rakho — null/khaali pair dene ka matlab mitana hai। */
    @Synchronized
    fun setAwsCredentials(providerId: String, credentials: AwsCredentials?) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        if (credentials == null ||
            credentials.accessKeyId.isBlank() || credentials.secretAccessKey.isBlank()
        ) {
            prefs.edit().remove(awsIvKey(id)).remove(awsCtKey(id)).apply()
            return
        }
        val payload = awsJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("access_key_id", credentials.accessKeyId.trim())
                put("secret_access_key", credentials.secretAccessKey.trim())
                credentials.sessionToken?.takeIf { it.isNotBlank() }
                    ?.let { put("session_token", it.trim()) }
            }
        )
        val (ivB64, ctB64) = crypto.encrypt(payload)
        prefs.edit()
            .putString(awsIvKey(id), ivB64)
            .putString(awsCtKey(id), ctB64)
            .apply()
    }

    /** AWS pair lao — na ho ya kharab ho toh null (koi fallback nahi)। */
    @Synchronized
    fun getAwsCredentials(providerId: String): AwsCredentials? {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return null
        val ivB64 = prefs.getString(awsIvKey(id), null) ?: return null
        val ctB64 = prefs.getString(awsCtKey(id), null) ?: return null
        val raw = crypto.decrypt(ivB64, ctB64)?.takeIf { it.isNotBlank() } ?: return null
        val obj = try {
            awsJson.parseToJsonElement(raw) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        val accessKeyId = (obj["access_key_id"] as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val secretAccessKey = (obj["secret_access_key"] as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val sessionToken = (obj["session_token"] as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() }
        return AwsCredentials(accessKeyId, secretAccessKey, sessionToken)
    }

    private fun oauthIvKey(providerId: String) = "oauth_iv_$providerId"
    private fun oauthCtKey(providerId: String) = "oauth_ct_$providerId"

    // ---------------------------------------------------------------
    // OAuth token bundle (§5 — codex / xai / qwen / copilot)
    //
    // Asal Hermes ke auth.json `providers.<id>` state ka Android
    // roop. Access/refresh token jodi EK encrypted JSON bundle me
    // rehti hai — aam key slot se alag keys par, taaki OAuth
    // rotation aam key ko bina matlab na chhede. Kaun sa token
    // "current" hai, yeh [OAuthCredentialResolver] tay karke aam
    // slot me mirror karta hai; store khud kuch decide nahi karta.
    // ---------------------------------------------------------------

    /** OAuth bundle rakho — null ya dono token khaali matlab mitana (logout). */
    @Synchronized
    fun setOAuthTokens(providerId: String, tokens: OAuthTokens?) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        if (tokens == null ||
            (tokens.accessToken.isBlank() && tokens.refreshToken.isNullOrBlank())
        ) {
            clearOAuthTokens(id)
            return
        }
        val payload = awsJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("access_token", tokens.accessToken.trim())
                tokens.refreshToken?.takeIf { it.isNotBlank() }
                    ?.let { put("refresh_token", it.trim()) }
                put("token_type", tokens.tokenType.ifBlank { "Bearer" })
                tokens.idToken?.takeIf { it.isNotBlank() }?.let { put("id_token", it) }
                tokens.expiresAtMs?.let { put("expires_at_ms", it) }
                tokens.lastRefresh?.takeIf { it.isNotBlank() }
                    ?.let { put("last_refresh", it) }
                tokens.authMode?.takeIf { it.isNotBlank() }?.let { put("auth_mode", it) }
                if (tokens.extras.isNotEmpty()) {
                    put("extras", buildJsonObject {
                        for ((key, value) in tokens.extras) put(key, value)
                    })
                }
            }
        )
        val (ivB64, ctB64) = crypto.encrypt(payload)
        prefs.edit()
            .putString(oauthIvKey(id), ivB64)
            .putString(oauthCtKey(id), ctB64)
            .apply()
    }

    /** OAuth bundle lao — na ho ya kharab ho toh null. Access ya refresh me se ek bhi ho toh bundle milta hai. */
    @Synchronized
    fun getOAuthTokens(providerId: String): OAuthTokens? {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return null
        val ivB64 = prefs.getString(oauthIvKey(id), null) ?: return null
        val ctB64 = prefs.getString(oauthCtKey(id), null) ?: return null
        val raw = crypto.decrypt(ivB64, ctB64)?.takeIf { it.isNotBlank() } ?: return null
        val obj = try {
            awsJson.parseToJsonElement(raw) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        val accessToken = (obj["access_token"] as? JsonPrimitive)?.contentOrNull ?: ""
        val refreshToken = (obj["refresh_token"] as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() }
        if (accessToken.isBlank() && refreshToken == null) return null
        val extras = LinkedHashMap<String, String>()
        val extrasObj = obj["extras"] as? JsonObject
        if (extrasObj != null) {
            for ((key, value) in extrasObj) {
                val text = (value as? JsonPrimitive)?.contentOrNull
                if (text != null) extras[key] = text
            }
        }
        return OAuthTokens(
            accessToken = accessToken,
            refreshToken = refreshToken,
            tokenType = (obj["token_type"] as? JsonPrimitive)
                ?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Bearer",
            idToken = (obj["id_token"] as? JsonPrimitive)
                ?.contentOrNull?.takeIf { it.isNotBlank() },
            expiresAtMs = (obj["expires_at_ms"] as? JsonPrimitive)
                ?.contentOrNull?.toLongOrNull(),
            lastRefresh = (obj["last_refresh"] as? JsonPrimitive)
                ?.contentOrNull?.takeIf { it.isNotBlank() },
            authMode = (obj["auth_mode"] as? JsonPrimitive)
                ?.contentOrNull?.takeIf { it.isNotBlank() },
            extras = extras
        )
    }

    /** OAuth bundle hai ya nahi (bina decrypt kiye poochna ho toh [getOAuthTokens] hi pakka raasta hai). */
    fun hasOAuthTokens(providerId: String): Boolean = getOAuthTokens(providerId) != null

    /** OAuth bundle mitao (logout) — aam key slot ko caller khud saaf karta hai. */
    @Synchronized
    fun clearOAuthTokens(providerId: String) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        prefs.edit().remove(oauthIvKey(id)).remove(oauthCtKey(id)).apply()
    }

    companion object {
        /** Default profile ki prefs file — profile-wise naam [com.hermes.agent.profiles.ProfileRegistry] deta hai (§4). */
        const val PREFS_NAME = "hermes_provider_keys"
        private const val KEYSTORE_ALIAS = "hermes_provider_keys"
    }
}

/**
 * Provider chunav (secret nahi) — kaun sa provider, kaun sa model,
 * base URL override. Saaf prefs me, par **koi default nahi**:
 * pehli baar teeno null hote hain.
 */
class ProviderConfigStore(
    private val context: Context,
    private val prefsName: String = PREFS_NAME,
    private val configPrefsName: String = HermesConfig.PREFS_FILE,
    private val configFilesDir: File? = null,
    /**
     * `display.language` ki jaanch (§4 i18n) — [hermesConfig]
     * ko aage diya jaata hai. HermesApp ise apne
     * ConfigLanguage se baandhta hai; na bandha ho toh config
     * set par bhasha ki koi jaanch nahi (purana vyavhaar).
     */
    private val displayLanguageValidator: ((String) -> String?)? = null
) {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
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
     * Chuna hua bahari memory provider (§3 — asal config ka
     * `memory.provider`). Khaali/core naam (default, builtin,
     * none) ka matlab built-in store only — woh jaanch
     * `isCoreMemoryProvider` karta hai; yaha sirf rakha naam
     * wapas milta hai. Koi default set NAHI hota.
     */
    fun getMemoryProviderName(): String? =
        prefs.getString(KEY_MEMORY_PROVIDER, null)?.takeIf { it.isNotBlank() }

    fun setMemoryProviderName(name: String?) {
        prefs.edit().apply {
            if (name.isNullOrBlank()) remove(KEY_MEMORY_PROVIDER)
            else putString(KEY_MEMORY_PROVIDER, name.trim().lowercase())
        }.apply()
    }

    /**
     * Holographic memory provider ki config (§3 — asal
     * config.yaml ka `plugins.hermes-memory-store` hissa:
     * db_path, auto_extract, default_trust, min_trust_threshold,
     * temporal_decay_half_life, hrr_dim, hrr_weight). Sirf wohi
     * keys milti hain jo kabhi rakhi gayi hon — koi default
     * yaha set NAHI hota; defaults provider ke andar hain,
     * asal ki tarah.
     */
    fun getHolographicConfig(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (key in HOLOGRAPHIC_CONFIG_KEYS) {
            val value = prefs.getString(KEY_HOLOGRAPHIC_PREFIX + key, null)
            if (!value.isNullOrBlank()) out[key] = value
        }
        return out
    }

    /** Holographic config likho — khaali value wala key hat jata hai. */
    fun saveHolographicConfig(values: Map<String, String>) {
        prefs.edit().apply {
            for (key in HOLOGRAPHIC_CONFIG_KEYS) {
                val value = values[key]
                if (value.isNullOrBlank()) remove(KEY_HOLOGRAPHIC_PREFIX + key)
                else putString(KEY_HOLOGRAPHIC_PREFIX + key, value.trim())
            }
        }.apply()
    }

    /**
     * ByteRover memory provider ki config (§3 — asal
     * config.yaml ka `memory.byterover` hissa: sirf
     * `auto_extract`). Cloud sync ki chaabi yaha NAHI rehti —
     * woh secret hai, isliye [ProviderKeyStore] ke
     * Keystore-encrypted hisse me "byterover" id ke neeche
     * rehti hai (asal `BRV_API_KEY` secret scope ka roop).
     * Sirf wohi keys milti hain jo kabhi rakhi gayi hon —
     * koi default yaha set NAHI hota.
     */
    fun getByteRoverConfig(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (key in BYTEROVER_CONFIG_KEYS) {
            val value = prefs.getString(KEY_BYTEROVER_PREFIX + key, null)
            if (!value.isNullOrBlank()) out[key] = value
        }
        return out
    }

    /** ByteRover config likho — khaali value wala key hat jata hai. */
    fun saveByteRoverConfig(values: Map<String, String>) {
        prefs.edit().apply {
            for (key in BYTEROVER_CONFIG_KEYS) {
                val value = values[key]
                if (value.isNullOrBlank()) remove(KEY_BYTEROVER_PREFIX + key)
                else putString(KEY_BYTEROVER_PREFIX + key, value.trim())
            }
        }.apply()
    }

    /**
     * RetainDB memory provider ki config (§3 — asal
     * config.yaml ka `memory.retaindb` hissa: sirf
     * `base_url` aur `project`). API key yaha NAHI rehti —
     * woh secret hai, isliye [ProviderKeyStore] ke
     * Keystore-encrypted hisse me "retaindb" id ke neeche
     * rehti hai (asal `RETAINDB_API_KEY` scoped secret ka
     * roop). Sirf wohi keys milti hain jo kabhi rakhi gayi
     * hon — koi default yaha set NAHI hota; defaults
     * provider ke andar hain, asal ki tarah.
     */
    fun getRetainDbConfig(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (key in RETAINDB_CONFIG_KEYS) {
            val value = prefs.getString(KEY_RETAINDB_PREFIX + key, null)
            if (!value.isNullOrBlank()) out[key] = value
        }
        return out
    }

    /** RetainDB config likho — khaali value wala key hat jata hai. */
    fun saveRetainDbConfig(values: Map<String, String>) {
        prefs.edit().apply {
            for (key in RETAINDB_CONFIG_KEYS) {
                val value = values[key]
                if (value.isNullOrBlank()) remove(KEY_RETAINDB_PREFIX + key)
                else putString(KEY_RETAINDB_PREFIX + key, value.trim())
            }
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

    /**
     * Provider ka api_mode override (§1) — user ne rakha ho toh
     * wahi ("anthropic_messages" / "codex_responses" /
     * "chat_completions"); na rakha
     * ho toh null, phir `ApiModeResolver` ki ladder (provider /
     * host / URL suffix) chalti hai. **Koi default nahi** — pehli
     * baar har provider ke liye null hota hai.
     */
    fun getApiMode(providerId: String): String? {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return null
        return prefs.getString(KEY_API_MODE_PREFIX + id, null)?.takeIf { it.isNotBlank() }
    }

    /** Api_mode override rakho/hatao — khaali dene ka matlab hatana hai. */
    fun setApiMode(providerId: String, apiMode: String?) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        prefs.edit().apply {
            if (apiMode.isNullOrBlank()) remove(KEY_API_MODE_PREFIX + id)
            else putString(KEY_API_MODE_PREFIX + id, apiMode.trim().lowercase())
        }.apply()
    }

    /**
     * Auxiliary (side-job) model — §1 auxiliary layer ke liye.
     * Sirf user ke configure karne par hota hai; **koi default
     * nahi**. Pehle task-khaas key (`auxiliary_model_<task>`),
     * phir aam key (`auxiliary_model`) dekhi jati hai; dono na
     * hon toh null — phir side-job session ke apne model se
     * hota hai (asal "auto" route).
     */
    fun getAuxiliaryModel(task: String?): String? {
        if (!task.isNullOrBlank()) {
            val perTask = prefs.getString(
                KEY_AUX_MODEL_PREFIX + task.trim().lowercase(), null
            )?.takeIf { it.isNotBlank() }
            if (perTask != null) return perTask
        }
        return prefs.getString(KEY_AUX_MODEL, null)?.takeIf { it.isNotBlank() }
    }

    /** Auxiliary model rakho/hatao — [task] null ho toh aam wala. */
    fun setAuxiliaryModel(task: String?, model: String?) {
        val key = if (task.isNullOrBlank()) {
            KEY_AUX_MODEL
        } else {
            KEY_AUX_MODEL_PREFIX + task.trim().lowercase()
        }
        prefs.edit().apply {
            if (model.isNullOrBlank()) remove(key) else putString(key, model.trim())
        }.apply()
    }

    /**
     * MoA (§1) reference models — sirf user ke configure karne
     * par. **Koi default list nahi**: khaali ho toh MoA band
     * rehta hai (asal Python preset ke baked defaults yaha
     * jaan-boojh kar NAHI laye gaye). Ek hi string me newline
     * ya comma se alag karke rakhe jate hain; padhne par saaf
     * karke milte hain (dedupe [Moa] apne paas karta hai).
     */
    fun getMoaReferenceModels(): List<String> {
        val raw = prefs.getString(KEY_MOA_REFERENCE_MODELS, null) ?: return emptyList()
        return raw.split('\n', ',')
            .map { it.trim() }
            .filter { it.isNotBlank() }
    }

    /** MoA reference models rakho — khaali list matlab MoA band. */
    fun setMoaReferenceModels(models: List<String>) {
        val cleaned = models.map { it.trim() }.filter { it.isNotBlank() }
        prefs.edit().apply {
            if (cleaned.isEmpty()) remove(KEY_MOA_REFERENCE_MODELS)
            else putString(KEY_MOA_REFERENCE_MODELS, cleaned.joinToString("\n"))
        }.apply()
    }

    /**
     * MoA aggregator model — user ne pin kiya ho toh wahi
     * synthesis karta hai; na ho toh null, phir session ka apna
     * model aggregator banta hai (koi default nahi).
     */
    fun getMoaAggregatorModel(): String? =
        prefs.getString(KEY_MOA_AGGREGATOR_MODEL, null)?.takeIf { it.isNotBlank() }

    fun setMoaAggregatorModel(model: String?) {
        prefs.edit().apply {
            if (model.isNullOrBlank()) remove(KEY_MOA_AGGREGATOR_MODEL)
            else putString(KEY_MOA_AGGREGATOR_MODEL, model.trim())
        }.apply()
    }

    /** MoA reference calls ka temperature — pin na ho toh null (provider default). */
    fun getMoaReferenceTemperature(): Double? =
        prefs.getString(KEY_MOA_REFERENCE_TEMPERATURE, null)?.toDoubleOrNull()

    fun setMoaReferenceTemperature(temperature: Double?) {
        prefs.edit().apply {
            if (temperature == null) remove(KEY_MOA_REFERENCE_TEMPERATURE)
            else putString(KEY_MOA_REFERENCE_TEMPERATURE, temperature.toString())
        }.apply()
    }

    /** MoA aggregator call ka temperature — pin na ho toh null (provider default). */
    fun getMoaAggregatorTemperature(): Double? =
        prefs.getString(KEY_MOA_AGGREGATOR_TEMPERATURE, null)?.toDoubleOrNull()

    fun setMoaAggregatorTemperature(temperature: Double?) {
        prefs.edit().apply {
            if (temperature == null) remove(KEY_MOA_AGGREGATOR_TEMPERATURE)
            else putString(KEY_MOA_AGGREGATOR_TEMPERATURE, temperature.toString())
        }.apply()
    }

    /**
     * MoA degraded policy — fail hue advisors ki khabar guidance
     * me dikhe ("loud", asal default) ya chup rahe ("silent").
     * Kharab value hamesha "loud" hi mani jati hai (asal coercion).
     */
    fun getMoaDegradedPolicy(): String =
        if (prefs.getString(KEY_MOA_DEGRADED_POLICY, null)?.trim()?.lowercase() == "silent") {
            "silent"
        } else {
            "loud"
        }

    fun setMoaDegradedPolicy(policy: String?) {
        prefs.edit().apply {
            if (policy.isNullOrBlank()) remove(KEY_MOA_DEGRADED_POLICY)
            else putString(KEY_MOA_DEGRADED_POLICY, policy.trim().lowercase())
        }.apply()
    }

    // ---------------------------------------------------------------
    // Bedrock / Vertex ki ghair-secret settings (§1) — region,
    // guardrail, project। Yeh chunav hain, secret nahi (secret
    // — AWS pair / SA JSON — Keystore wale hisse me rehta hai)।
    // **Koi default nahi**: pehli baar sab null; region ka
    // faisla client apni precedence se karta hai (asal
    // `resolve_bedrock_region` / `_resolve_region`)।
    // ---------------------------------------------------------------

    /** Bedrock region override (jaise "eu-west-1") — na rakha ho toh null। */
    fun getBedrockRegion(providerId: String): String? =
        prefs.getString(KEY_BEDROCK_REGION_PREFIX + providerId.trim().lowercase(), null)
            ?.takeIf { it.isNotBlank() }

    fun setBedrockRegion(providerId: String, region: String?) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        prefs.edit().apply {
            if (region.isNullOrBlank()) remove(KEY_BEDROCK_REGION_PREFIX + id)
            else putString(KEY_BEDROCK_REGION_PREFIX + id, region.trim().lowercase())
        }.apply()
    }

    /**
     * Bedrock guardrail (asal config.yaml `bedrock.guardrail`) —
     * identifier + version dono rakhe hon tabhi banta hai;
     * warna null (guardrailConfig bheja hi nahi jata)।
     */
    fun getBedrockGuardrail(providerId: String): BedrockGuardrail? {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return null
        val identifier = prefs.getString(KEY_BEDROCK_GUARDRAIL_ID_PREFIX + id, null)
            ?.takeIf { it.isNotBlank() } ?: return null
        val version = prefs.getString(KEY_BEDROCK_GUARDRAIL_VERSION_PREFIX + id, null)
            ?.takeIf { it.isNotBlank() } ?: return null
        return BedrockGuardrail(
            identifier = identifier,
            version = version,
            streamProcessingMode = prefs
                .getString(KEY_BEDROCK_GUARDRAIL_STREAM_MODE_PREFIX + id, null)
                ?.takeIf { it.isNotBlank() },
            trace = prefs.getString(KEY_BEDROCK_GUARDRAIL_TRACE_PREFIX + id, null)
                ?.takeIf { it.isNotBlank() }
        )
    }

    fun setBedrockGuardrail(providerId: String, guardrail: BedrockGuardrail?) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        prefs.edit().apply {
            if (guardrail == null) {
                remove(KEY_BEDROCK_GUARDRAIL_ID_PREFIX + id)
                remove(KEY_BEDROCK_GUARDRAIL_VERSION_PREFIX + id)
                remove(KEY_BEDROCK_GUARDRAIL_STREAM_MODE_PREFIX + id)
                remove(KEY_BEDROCK_GUARDRAIL_TRACE_PREFIX + id)
            } else {
                putString(KEY_BEDROCK_GUARDRAIL_ID_PREFIX + id, guardrail.identifier.trim())
                putString(KEY_BEDROCK_GUARDRAIL_VERSION_PREFIX + id, guardrail.version.trim())
                if (guardrail.streamProcessingMode.isNullOrBlank()) {
                    remove(KEY_BEDROCK_GUARDRAIL_STREAM_MODE_PREFIX + id)
                } else {
                    putString(
                        KEY_BEDROCK_GUARDRAIL_STREAM_MODE_PREFIX + id,
                        guardrail.streamProcessingMode.trim()
                    )
                }
                if (guardrail.trace.isNullOrBlank()) {
                    remove(KEY_BEDROCK_GUARDRAIL_TRACE_PREFIX + id)
                } else {
                    putString(KEY_BEDROCK_GUARDRAIL_TRACE_PREFIX + id, guardrail.trace.trim())
                }
            }
        }.apply()
    }

    /** Vertex region override (jaise "us-central1") — na rakha ho toh null (phir URL/SA > `global`)। */
    fun getVertexRegion(providerId: String): String? =
        prefs.getString(KEY_VERTEX_REGION_PREFIX + providerId.trim().lowercase(), null)
            ?.takeIf { it.isNotBlank() }

    fun setVertexRegion(providerId: String, region: String?) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        prefs.edit().apply {
            if (region.isNullOrBlank()) remove(KEY_VERTEX_REGION_PREFIX + id)
            else putString(KEY_VERTEX_REGION_PREFIX + id, region.trim())
        }.apply()
    }

    /** Vertex project override (asal `VERTEX_PROJECT_ID`) — na rakha ho toh null। */
    fun getVertexProjectId(providerId: String): String? =
        prefs.getString(KEY_VERTEX_PROJECT_PREFIX + providerId.trim().lowercase(), null)
            ?.takeIf { it.isNotBlank() }

    fun setVertexProjectId(providerId: String, projectId: String?) {
        val id = providerId.trim().lowercase()
        if (id.isEmpty()) return
        prefs.edit().apply {
            if (projectId.isNullOrBlank()) remove(KEY_VERTEX_PROJECT_PREFIX + id)
            else putString(KEY_VERTEX_PROJECT_PREFIX + id, projectId.trim())
        }.apply()
    }

    // ------------------------------------------------------------------
    // §4 config pul — kendriya HermesConfig ke saath
    //
    // Upar ki saari typed accessors bilkul vaise hi chalti hain
    // (purane pathak bina badle). Naya kendriya config store
    // (§4, config package) is store ko apna LegacyBridge bana
    // kar purani keys ko dotted config paths ke roop me padhta
    // hai, aur un paths par set hone par purani jagah par bhi
    // likhta hai — taaki dono duniya hamesha ek hi sach dekhe.
    // ------------------------------------------------------------------

    /**
     * Kendriya config store (§4) — is store ke bridge ke saath.
     * Profile-wise roop me config tree ki prefs file aur
     * filesDir (curator logs wagairah ke liye) profile ke
     * home se aate hain; default profile par bilkul waisa hi
     * banta hai jaisa pehle banta tha.
     */
    val hermesConfig: HermesConfig by lazy {
        HermesConfig(
            HermesConfig.PrefsConfigBacking(
                context.getSharedPreferences(configPrefsName, Context.MODE_PRIVATE)
            ),
            ConfigLegacyBridgeImpl(),
            configFilesDir ?: context.filesDir,
            displayLanguageValidator = displayLanguageValidator
        )
    }

    /** §4: kendriya (merged) config se dotted path ki value. */
    fun getConfigValue(dottedKey: String): JsonElement? = hermesConfig.get(dottedKey)

    /**
     * §4: kendriya config me string value set karo (asal
     * `set_config_value` ka poora raasta — jaanch, coercion,
     * guards). Chetaavni string return hoti hai (agar ho).
     */
    fun setConfigValue(dottedKey: String, rawValue: String, force: Boolean = false): String? =
        hermesConfig.setFromString(dottedKey, rawValue, force)

    /** §4: kendriya config se dotted key hatao. */
    fun unsetConfigValue(dottedKey: String): Boolean = hermesConfig.unsetValue(dottedKey)

    /** prefs me maujood per-task auxiliary keys ki soochi (bridge ke liye). */
    private fun knownAuxiliaryTaskKeys(): List<String> =
        prefs.all.keys
            .filter { it.startsWith(KEY_AUX_MODEL_PREFIX) && it != KEY_AUX_MODEL }
            .map { it.removePrefix(KEY_AUX_MODEL_PREFIX) }
            .filter { it.isNotEmpty() }

    /** Holographic ki stored string ko JSON roop me (bridge ke liye). */
    private fun holographicValueToJson(key: String, raw: String?): JsonElement? {
        if (raw == null) return null
        return when (key) {
            "auto_extract" -> JsonPrimitive(raw.toBooleanStrictOrNull() ?: false)
            "hrr_dim" -> JsonPrimitive(raw.toIntOrNull() ?: 512)
            "default_trust", "min_trust_threshold",
            "temporal_decay_half_life", "hrr_weight" ->
                JsonPrimitive(raw.toDoubleOrNull() ?: 0.0)
            else -> JsonPrimitive(raw)
        }
    }

    /**
     * HermesConfig ka purana-keys wala pul. Sirf andar ke liye —
     * bahar ke pathak [hermesConfig] ya typed accessors istemaal
     * karte hain.
     */
    private inner class ConfigLegacyBridgeImpl :
        HermesConfig.LegacyBridge, HermesConfig.AuxTaskListing {

        override fun auxiliaryTaskKeys(): List<String> = knownAuxiliaryTaskKeys()

        override fun legacyValue(dottedKey: String): JsonElement? {
            return when {
                dottedKey == "model.provider" ->
                    getSelectedProviderId()?.let { JsonPrimitive(it) }
                dottedKey == "model.default" ->
                    getSelectedModel()?.let { JsonPrimitive(it) }
                dottedKey == "memory.provider" ->
                    getMemoryProviderName()?.let { JsonPrimitive(it) }
                dottedKey == "moa.reference_models" ->
                    JsonArray(getMoaReferenceModels().map { JsonPrimitive(it) })
                dottedKey == "moa.aggregator_model" ->
                    getMoaAggregatorModel()?.let { JsonPrimitive(it) }
                dottedKey == "moa.reference_temperature" ->
                    getMoaReferenceTemperature()?.let { JsonPrimitive(it) }
                dottedKey == "moa.aggregator_temperature" ->
                    getMoaAggregatorTemperature()?.let { JsonPrimitive(it) }
                dottedKey == "moa.degraded_policy" ->
                    JsonPrimitive(getMoaDegradedPolicy())
                dottedKey == "memory.retaindb.base_url" ->
                    getRetainDbConfig()["base_url"]?.let { JsonPrimitive(it) }
                dottedKey == "memory.retaindb.project" ->
                    getRetainDbConfig()["project"]?.let { JsonPrimitive(it) }
                dottedKey == "memory.byterover.auto_extract" ->
                    getByteRoverConfig()["auto_extract"]?.let {
                        JsonPrimitive(it.toBooleanStrictOrNull() ?: false)
                    }
                dottedKey.startsWith("auxiliary.") && dottedKey.endsWith(".model") -> {
                    val task = dottedKey.removePrefix("auxiliary.").removeSuffix(".model")
                    getAuxiliaryModel(task)?.let { JsonPrimitive(it) }
                }
                dottedKey.startsWith("providers.") && dottedKey.endsWith(".base_url") -> {
                    val id = dottedKey.removePrefix("providers.").removeSuffix(".base_url")
                    getBaseUrlOverride(id)?.let { JsonPrimitive(it) }
                }
                dottedKey.startsWith("providers.") && dottedKey.endsWith(".api_mode") -> {
                    val id = dottedKey.removePrefix("providers.").removeSuffix(".api_mode")
                    getApiMode(id)?.let { JsonPrimitive(it) }
                }
                dottedKey.startsWith("plugins.hermes-memory-store.") -> {
                    val key = dottedKey.removePrefix("plugins.hermes-memory-store.")
                    holographicValueToJson(key, getHolographicConfig()[key])
                }
                else -> null
            }
        }

        override fun applyLegacy(dottedKey: String, value: JsonElement): Boolean {
            val clear = value == JsonNull
            val text = (value as? JsonPrimitive)?.contentOrNull
            return when {
                dottedKey == "model.provider" -> {
                    if (clear) setSelectedProviderId(null)
                    else text?.let { setSelectedProviderId(it) }
                    true
                }
                dottedKey == "model.default" -> {
                    if (clear) setSelectedModel(null)
                    else text?.let { setSelectedModel(it) }
                    true
                }
                dottedKey == "memory.provider" -> {
                    setMemoryProviderName(if (clear) null else text)
                    true
                }
                dottedKey == "moa.reference_models" -> {
                    if (clear) {
                        setMoaReferenceModels(emptyList())
                    } else if (value is JsonArray) {
                        setMoaReferenceModels(
                            value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        )
                    }
                    true
                }
                dottedKey == "moa.aggregator_model" -> {
                    setMoaAggregatorModel(if (clear) null else text)
                    true
                }
                dottedKey == "moa.reference_temperature" -> {
                    val number = (value as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                    setMoaReferenceTemperature(if (clear) null else number)
                    true
                }
                dottedKey == "moa.aggregator_temperature" -> {
                    val number = (value as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                    setMoaAggregatorTemperature(if (clear) null else number)
                    true
                }
                dottedKey == "moa.degraded_policy" -> {
                    setMoaDegradedPolicy(if (clear) null else text)
                    true
                }
                dottedKey == "memory.retaindb.base_url" ||
                    dottedKey == "memory.retaindb.project" -> {
                    val field = if (dottedKey.endsWith("base_url")) "base_url" else "project"
                    val updated = getRetainDbConfig().toMutableMap()
                    if (clear || text == null) updated.remove(field) else updated[field] = text
                    saveRetainDbConfig(updated)
                    true
                }
                dottedKey == "memory.byterover.auto_extract" -> {
                    val flag = (value as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
                    val updated = getByteRoverConfig().toMutableMap()
                    if (clear || flag == null) updated.remove("auto_extract")
                    else updated["auto_extract"] = flag.toString()
                    saveByteRoverConfig(updated)
                    true
                }
                dottedKey.startsWith("auxiliary.") && dottedKey.endsWith(".model") -> {
                    val task = dottedKey.removePrefix("auxiliary.").removeSuffix(".model")
                    setAuxiliaryModel(task, if (clear) null else text)
                    true
                }
                dottedKey.startsWith("providers.") && dottedKey.endsWith(".base_url") -> {
                    val id = dottedKey.removePrefix("providers.").removeSuffix(".base_url")
                    setBaseUrlOverride(id, if (clear) null else text)
                    true
                }
                dottedKey.startsWith("providers.") && dottedKey.endsWith(".api_mode") -> {
                    val id = dottedKey.removePrefix("providers.").removeSuffix(".api_mode")
                    setApiMode(id, if (clear) null else text)
                    true
                }
                dottedKey.startsWith("plugins.hermes-memory-store.") -> {
                    val key = dottedKey.removePrefix("plugins.hermes-memory-store.")
                    if (key !in HOLOGRAPHIC_CONFIG_KEYS) {
                        false
                    } else {
                        val updated = getHolographicConfig().toMutableMap()
                        if (clear) {
                            updated.remove(key)
                        } else {
                            val stored = when (value) {
                                is JsonPrimitive -> value.content
                                else -> value.toString()
                            }
                            updated[key] = stored
                        }
                        saveHolographicConfig(updated)
                        true
                    }
                }
                else -> false
            }
        }
    }

    companion object {
        /** Default profile ki prefs file — profile-wise naam [com.hermes.agent.profiles.ProfileRegistry] deta hai (§4). */
        const val PREFS_NAME = "hermes_provider_config"

        /** Chune hue provider ki prefs key — profile clone/seed ke liye khuli (§4). */
        const val KEY_SELECTED_PROVIDER = "selected_provider"

        /** Chune hue model ki prefs key — profile clone/seed ke liye khuli (§4). */
        const val KEY_SELECTED_MODEL = "selected_model"
        private const val KEY_MEMORY_PROVIDER = "memory_provider"
        private const val KEY_HOLOGRAPHIC_PREFIX = "holographic_"
        private const val KEY_BYTEROVER_PREFIX = "byterover_"
        private const val KEY_RETAINDB_PREFIX = "retaindb_"

        /** ByteRover plugin ki jaani-hui gair-secret config keys (§3 — asal `memory.byterover`). */
        private val BYTEROVER_CONFIG_KEYS = listOf("auto_extract")

        /** RetainDB plugin ki jaani-hui gair-secret config keys (§3 — asal `memory.retaindb`). */
        private val RETAINDB_CONFIG_KEYS = listOf("base_url", "project")

        /** Holographic plugin ki jaani-hui config keys (§3 — asal `plugins.hermes-memory-store`). */
        private val HOLOGRAPHIC_CONFIG_KEYS = listOf(
            "db_path", "auto_extract", "default_trust", "min_trust_threshold",
            "temporal_decay_half_life", "hrr_dim", "hrr_weight"
        )
        private const val KEY_BASE_URL_PREFIX = "base_url_"
        private const val KEY_API_MODE_PREFIX = "api_mode_"
        private const val KEY_AUX_MODEL = "auxiliary_model"
        private const val KEY_AUX_MODEL_PREFIX = "auxiliary_model_"
        private const val KEY_MOA_REFERENCE_MODELS = "moa_reference_models"
        private const val KEY_MOA_AGGREGATOR_MODEL = "moa_aggregator_model"
        private const val KEY_MOA_REFERENCE_TEMPERATURE = "moa_reference_temperature"
        private const val KEY_MOA_AGGREGATOR_TEMPERATURE = "moa_aggregator_temperature"
        private const val KEY_MOA_DEGRADED_POLICY = "moa_degraded_policy"
        private const val KEY_BEDROCK_REGION_PREFIX = "bedrock_region_"
        private const val KEY_BEDROCK_GUARDRAIL_ID_PREFIX = "bedrock_guardrail_id_"
        private const val KEY_BEDROCK_GUARDRAIL_VERSION_PREFIX = "bedrock_guardrail_version_"
        private const val KEY_BEDROCK_GUARDRAIL_STREAM_MODE_PREFIX = "bedrock_guardrail_stream_mode_"
        private const val KEY_BEDROCK_GUARDRAIL_TRACE_PREFIX = "bedrock_guardrail_trace_"
        private const val KEY_VERTEX_REGION_PREFIX = "vertex_region_"
        private const val KEY_VERTEX_PROJECT_PREFIX = "vertex_project_"
    }
}
