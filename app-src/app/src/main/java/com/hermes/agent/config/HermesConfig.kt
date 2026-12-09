package com.hermes.agent.config

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.hermes.agent.config.ConfigTree.plusEntry
import com.hermes.agent.config.ConfigTree.stringOrNull

/**
 * Kendriya config store — PARITY_LIST §4 (asal
 * `hermes_cli/config.py` ke load_config / save_config /
 * set_config_value / unset_config_value / check_config_version /
 * migrate_config ka Android roop).
 *
 * Android par config.yaml file ki jagah SharedPreferences hai:
 * RAW user tree ek JSON string ke roop me `hermes_config` prefs
 * file me rehta hai. Defaults kabhi save nahi hote — sirf user
 * ki spasht (explicit) settings bachi rehti hain, bilkul asal
 * ke `save_config` ki tarah.
 *
 * Purani settings (ProviderConfigStore ki SharedPreferences
 * keys) [LegacyBridge] se is tree ke upar ek pardah (overlay)
 * ki tarah padhi jaati hain — purane saare pathak (reader)
 * bilkul vaise hi chalte rehte hain, aur un keys par set karne
 * se purani jagah par bhi likha jata hai taaki purana reader
 * hamesha taaza value dekhe. Bridge sirf un thodi-si keys ko
 * chhoota hai jo app pehle se istemaal karta hai; baaki poora
 * tree naya hai.
 *
 * Neeyam (pakke):
 * - Provider/model/api-key ka koi default yaha se KABHI set
 *   nahi hota. `model` ka default "" hai = "chuna nahi gaya".
 * - Credential-aakar ki keys (API_KEY/TOKEN/SECRET) plain prefs
 *   me kabhi nahi jaati — woh Keystore me rehti hain; aisi key
 *   par set karne ki koshish mana hoti hai.
 * - Koi bhi operation maujooda user setting ko chhupke se
 *   wipe/reset nahi karta. Kharab (corrupt) stored JSON par
 *   aakhri achhi nakal (last-known-good) chalti hai aur
 *   migration ruk jaata hai — data kabhi nahi udta.
 */
class HermesConfig(
    private val backing: ConfigBacking,
    private val legacyBridge: LegacyBridge? = null,
    private val filesDir: File? = null,
    private val envLookup: (String) -> String? = { name -> System.getenv(name) },
    /**
     * `display.language` ki jaanch (§4 i18n — asal
     * `hermes_cli/config_language.py` ka bandhan). Bandha ho
     * toh setFromString us dotted key par isse poochta hai:
     * lautti string = inkaar ka sandesh (set rukta hai),
     * null = manzoor. Na bandha ho toh koi jaanch nahi
     * (purana vyavhaar). HermesApp ise ConfigLanguage se
     * baandhta hai; validator khud koi value nahi badalta.
     */
    private val displayLanguageValidator: ((String) -> String?)? = null
) {

    /** Android ke liye: SharedPreferences ke peeche wala store. */
    constructor(
        context: Context,
        legacyBridge: LegacyBridge? = null
    ) : this(
        PrefsConfigBacking(
            context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        ),
        legacyBridge,
        context.filesDir
    )

    /** Config ke peeche ka asal bhandaar (prefs ya test ke liye memory). */
    interface ConfigBacking {
        fun read(): String?
        fun write(value: String)
    }

    /** SharedPreferences par based backing. */
    class PrefsConfigBacking(private val prefs: SharedPreferences) : ConfigBacking {
        override fun read(): String? = prefs.getString(KEY_CONFIG_TREE, null)
        override fun write(value: String) {
            prefs.edit().putString(KEY_CONFIG_TREE, value).apply()
        }
    }

    /**
     * Purani ProviderConfigStore keys ka pul. Har function ek
     * dotted config path ke liye hai; bridge jise nahi pehchanta
     * uske liye null/false deta hai.
     */
    interface LegacyBridge {
        /** Is dotted path ki purani jagah wali value (nahi ho toh null). */
        fun legacyValue(dottedKey: String): JsonElement?

        /**
         * Is dotted path ki value purani jagah par bhi likho.
         * @return true agar path bridge ka hai (likha gaya).
         */
        fun applyLegacy(dottedKey: String, value: JsonElement): Boolean
    }

    /** Asal `ConfigVersionStatus` (config_version_stamp.py). */
    data class ConfigVersionStatus(
        val currentVersion: Int,
        val latestVersion: Int,
        val needsMigration: Boolean,
        val isUnversionedCurrent: Boolean
    )

    companion object {
        const val PREFS_FILE: String = "hermes_config"
        const val KEY_CONFIG_TREE: String = "config_tree"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        /**
         * Woh dotted paths jo [LegacyBridge] se pardah ki tarah
         * padhe jaate hain (auxiliary tasks iske alawa hain —
         * [AuxTaskListing] se aate hain).
         */
        val LEGACY_OVERLAY_PATHS: List<String> = listOf(
            "model.provider",
            "model.default",
            "memory.provider",
            "moa.reference_models",
            "moa.aggregator_model",
            "moa.reference_temperature",
            "moa.aggregator_temperature",
            "moa.degraded_policy",
            "memory.retaindb.base_url",
            "memory.retaindb.project",
            "memory.byterover.auto_extract",
            "plugins.hermes-memory-store.db_path",
            "plugins.hermes-memory-store.auto_extract",
            "plugins.hermes-memory-store.default_trust",
            "plugins.hermes-memory-store.min_trust_threshold",
            "plugins.hermes-memory-store.temporal_decay_half_life",
            "plugins.hermes-memory-store.hrr_dim",
            "plugins.hermes-memory-store.hrr_weight"
        )
    }

    private val listeners = ArrayList<(String) -> Unit>()

    /** Aakhri achhi padhi hui raw nakal — corrupt store par yahi chalti hai. */
    @Volatile
    private var lastKnownGoodRaw: JsonObject = JsonObject(emptyMap())

    // ---------------------------------------------------------------
    // Raw padhna / likhna
    // ---------------------------------------------------------------

    /**
     * RAW user config (bina defaults ke). Kharab JSON par
     * aakhri achhi nakal milti hai — kabhi crash nahi, kabhi
     * wipe nahi.
     */
    @Synchronized
    fun rawConfig(): JsonObject {
        val stored = backing.read()
        if (stored.isNullOrBlank()) {
            lastKnownGoodRaw = JsonObject(emptyMap())
            return lastKnownGoodRaw
        }
        return try {
            val parsed = json.parseToJsonElement(stored)
            if (parsed is JsonObject) {
                lastKnownGoodRaw = parsed
                parsed
            } else {
                lastKnownGoodRaw
            }
        } catch (_: Exception) {
            lastKnownGoodRaw
        }
    }

    /** Stored value padhne yogya hai ya nahi (migration ki suraksha jaanch). */
    @Synchronized
    fun storedConfigReadable(): Boolean {
        val stored = backing.read() ?: return true
        if (stored.isBlank()) return true
        return try {
            json.parseToJsonElement(stored) is JsonObject
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Asal `save_config` — raw tree save karo. Default-strip
     * ON ho toh (asal ka migrate wala raasta) woh patte gir
     * jaate hain jo default ke barabar hain, par [raw] me
     * spasht maujood har path hamesha bacha rehta hai.
     */
    @Synchronized
    fun saveRawConfig(raw: JsonObject, stripDefaults: Boolean = false) {
        val toSave = if (stripDefaults) {
            ConfigTree.stripDefaultValues(
                raw,
                ConfigDefaults.DEFAULT_CONFIG,
                ConfigTree.explicitConfigPaths(raw)
            )
        } else {
            raw
        }
        backing.write(json.encodeToString(JsonObject.serializer(), toSave))
        lastKnownGoodRaw = toSave
    }

    // ---------------------------------------------------------------
    // Load (asal load_config / load_user_config_effective)
    // ---------------------------------------------------------------

    /**
     * Legacy pardah: purani keys ki values ko tree ke upar rakho.
     * Purani jagah hi aaj ke pathako ki sachai hai, isliye woh
     * jeet-ti hai.
     */
    private fun applyLegacyOverlay(tree: JsonObject): JsonObject {
        val bridge = legacyBridge ?: return tree
        var result = tree
        for (path in LEGACY_OVERLAY_PATHS) {
            val value = bridge.legacyValue(path) ?: continue
            result = try {
                ConfigTree.setNested(result, path, value)
            } catch (_: Exception) {
                result
            }
        }
        // auxiliary.<task>.model — task naam badalte rehte hain,
        // isliye bridge se jaane hue tasko ki soochi alag se.
        for (task in bridgeLegacyAuxTasks()) {
            val path = "auxiliary.$task.model"
            val value = bridge.legacyValue(path) ?: continue
            result = try {
                ConfigTree.setNested(result, path, value)
            } catch (_: Exception) {
                result
            }
        }
        return result
    }

    private fun bridgeLegacyAuxTasks(): List<String> =
        (legacyBridge as? AuxTaskListing)?.auxiliaryTaskKeys() ?: emptyList()

    /** Bridge chahe toh auxiliary task keys ki soochi de sakta hai. */
    interface AuxTaskListing {
        fun auxiliaryTaskKeys(): List<String>
    }

    /**
     * Asal `load_config` — defaults + user config (deep merge) +
     * canonical roop + ${VAR} vistaar + legacy pardah.
     */
    @Synchronized
    fun load(): JsonObject {
        var merged = ConfigTree.deepCopy(ConfigDefaults.DEFAULT_CONFIG)
        val raw = rawConfig()
        val relocated = ConfigTree.normalizeMaxTurnsConfig(raw)
        merged = ConfigTree.deepMerge(merged, relocated)
        merged = applyLegacyOverlay(merged)
        merged = ConfigTree.canonicalizeConfig(merged)
        return ConfigTree.expandEnvVars(merged, envLookup) as? JsonObject ?: merged
    }

    /**
     * Asal `load_user_config_effective` — SIRF user ki layer
     * (bina defaults ke). Maujoodgi-jaanch (presence) karne wale
     * pathako ke liye.
     */
    @Synchronized
    fun loadEffective(): JsonObject {
        var user = rawConfig()
        user = ConfigTree.expandEnvVars(user, envLookup) as? JsonObject ?: user
        user = applyLegacyOverlay(user)
        return ConfigTree.canonicalizeConfig(user)
    }

    // ---------------------------------------------------------------
    // Typed pathak (dotted keys)
    // ---------------------------------------------------------------

    /** Merged config se dotted path ki value. */
    fun get(dottedKey: String): JsonElement? =
        ConfigTree.getNested(load(), dottedKey)

    /** Merged config se string (nahi ho toh [fallback]). */
    fun getString(dottedKey: String, fallback: String = ""): String =
        get(dottedKey).stringOrNull() ?: fallback

    /** Merged config se bool (nahi ho toh [fallback]). */
    fun getBoolean(dottedKey: String, fallback: Boolean = false): Boolean {
        val value = get(dottedKey) ?: return fallback
        return ConfigTree.truthy(value)
    }

    /** Merged config se long (nahi ho toh [fallback]). */
    fun getLong(dottedKey: String, fallback: Long = 0L): Long =
        ConfigTree.run { get(dottedKey).longOrNull() } ?: fallback

    /** Merged config se double (nahi ho toh [fallback]). */
    fun getDouble(dottedKey: String, fallback: Double = 0.0): Double =
        ConfigTree.run { get(dottedKey).doubleOrNull() } ?: fallback

    /** Sirf user layer (effective) se dotted path ki value. */
    fun getEffective(dottedKey: String): JsonElement? =
        ConfigTree.getNested(loadEffective(), dottedKey)

    // ---------------------------------------------------------------
    // Set / Unset (asal set_config_value / unset_config_value)
    // ---------------------------------------------------------------

    /**
     * Tay (typed) value set karo — RAW user tree me likhta hai.
     * Bridge wali key ho toh purani jagah par bhi likhta hai.
     * @return chetaavni (agar koi ho)
     */
    @Synchronized
    fun setValue(dottedKey: String, value: JsonElement): String? {
        val warning = writeRawValue(dottedKey, value, force = false)
        notifyListeners(dottedKey)
        return warning
    }

    /**
     * Asal `set_config_value` ka poora raasta (string value ke
     * liye): key jaanch → coercion → section guard → container
     * guard → set. Credential keys mana hain (Keystore ki taraf
     * ishara karke).
     *
     * @return chetaavni (agar koi ho)
     * @throws ConfigWriteException mana karne par (asal ka SystemExit roop)
     */
    @Synchronized
    fun setFromString(dottedKey: String, rawValue: String, force: Boolean = false): String? {
        // Key ki shakal (asal _validate_config_key se pehle wala hissa)
        val keyParts = ConfigTree.splitKeyPath(dottedKey)
        if (keyParts.isEmpty() || keyParts.any { it.isEmpty() }) {
            throw ConfigWriteException("Invalid config key: '$dottedKey'.")
        }
        // Credential keys: asal .env me jaati hain; Android par
        // Keystore me — plain config me kabhi nahi.
        val envName = dottedKey.uppercase().replace('.', '_').replace('-', '_')
        if (ConfigValidation.isEnvConfigKey(envName) ||
            ConfigValidation.isEnvConfigKey(dottedKey)
        ) {
            throw ConfigWriteException(
                "'$dottedKey' looks like a credential. API keys are stored " +
                    "in the Android Keystore (Settings → provider key), never " +
                    "in the plain config."
            )
        }
        // Jaani-pehchaani key hai?
        ConfigValidation.validateConfigKey(dottedKey)
        // display.language ki jaanch (§4 i18n — asal
        // `hermes config set` config_language.display_language_error
        // chalata hai): validator bandha ho toh agyaat bhasha
        // par set rukta hai; khaali value (auto-detect)
        // hamesha manzoor hai (validator khud deta hai).
        // Set ke BAAD cache reset change-listener se hota hai
        // (HermesApp bandhta hai — asal bhi safal set ke baad
        // reset_language_cache() chalata hai).
        if (dottedKey == "display.language" && displayLanguageValidator != null) {
            val languageError = displayLanguageValidator.invoke(rawValue)
            if (languageError != null) {
                throw ConfigWriteException(languageError)
            }
        }

        val raw = rawConfig()
        val defaultLeaf = ConfigValidation.defaultValueForKey(dottedKey)
        var coerced = ConfigValidation.coerceConfigSetValue(dottedKey, rawValue, defaultLeaf)
        // model.* set karte waqt scalar `model` string ko map banao (asal)
        var workingRaw = raw
        val rawModel = raw["model"]
        if (keyParts.first() == "model" && keyParts.size >= 2 &&
            rawModel is JsonPrimitive && rawModel.isString && rawModel.content.isNotEmpty()
        ) {
            workingRaw = raw.plusEntry("model", ConfigTree.obj("default" to rawModel.content))
        }
        // Section guard (single-segment keys)
        var effectiveKey = dottedKey
        if (keyParts.size == 1) {
            val guard = ConfigValidation.guardSectionOverwrite(
                dottedKey, coerced, workingRaw, force
            )
            effectiveKey = guard.effectiveKey
            coerced = guard.effectiveValue
            if (guard.warning != null) {
                // Chetaavni ke saath aage badho
                writeRawValueInternal(effectiveKey, coerced, workingRaw, force)
                notifyListeners(effectiveKey)
                return guard.warning
            }
            if (effectiveKey != dottedKey) {
                // model → model.default redirect
                writeRawValueInternal(effectiveKey, coerced, workingRaw, force)
                notifyListeners(effectiveKey)
                return null
            }
        }
        val warning = writeRawValueInternal(effectiveKey, coerced, workingRaw, force)
        notifyListeners(effectiveKey)
        return warning
    }

    /**
     * RAW tree me ek value likho (bina dobara padhe) — set ke
     * andar ke kadam. Container jaanch + one-item-list badlaav
     * yahi hota hai.
     */
    private fun writeRawValueInternal(
        dottedKey: String,
        value: JsonElement,
        raw: JsonObject,
        force: Boolean
    ): String? {
        val coerced = ConfigValidation.coerceScalarAsList(dottedKey, value, raw)
        val warning = ConfigValidation.checkContainerType(dottedKey, coerced, raw, force)
        val updated = ConfigTree.setNested(raw, dottedKey, coerced)
        saveRawConfig(updated)
        legacyBridge?.applyLegacy(dottedKey, coerced)
        return warning
    }

    /** Tay value ke liye raw write (setValue ka raasta). */
    private fun writeRawValue(dottedKey: String, value: JsonElement, force: Boolean): String? {
        if (dottedKey.isBlank() || ConfigTree.splitKeyPath(dottedKey).any { it.isEmpty() }) {
            throw ConfigWriteException("Invalid config key: '$dottedKey'.")
        }
        return writeRawValueInternal(dottedKey, value, rawConfig(), force)
    }

    /**
     * Asal `unset_config_value` — dotted key hatao. Upar ke
     * khaali containers bhi saaf hote hain (asal ka vyavhaar).
     * Bridge wali key ho toh purani jagah se bhi hat ti hai
     * (JsonNull bhej kar — bridge use "khaali" samajhta hai).
     * @return hataya gaya ya nahi
     */
    @Synchronized
    fun unsetValue(dottedKey: String): Boolean {
        val raw = rawConfig()
        val (updated, removed) = ConfigTree.unsetNested(raw, dottedKey)
        if (removed) {
            saveRawConfig(updated)
        }
        val legacyRemoved = legacyBridge?.applyLegacy(dottedKey, JsonNull) ?: false
        if (removed || legacyRemoved) {
            notifyListeners(dottedKey)
        }
        return removed || legacyRemoved
    }

    // ---------------------------------------------------------------
    // Badlaav ki soochna (Android jod — asal me file-watch hai)
    // ---------------------------------------------------------------

    /**
     * Badlaav sunne wala jodo. Asal Hermes me koi in-process
     * listener API nahi hai (surfaces file watch karte hain);
     * Android par yahi uska roop hai — set/unset/migrate ke
     * save ke baad dotted key ke saath bulaya jata hai ("*" =
     * poora tree badla).
     */
    fun addChangeListener(listener: (String) -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    /** Badlaav sunne wala hatao. */
    fun removeChangeListener(listener: (String) -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    private fun notifyListeners(dottedKey: String) {
        val snapshot = synchronized(listeners) { ArrayList(listeners) }
        for (listener in snapshot) {
            try {
                listener(dottedKey)
            } catch (_: Exception) {
                // Ek kharab listener baakio ko nahi rokta.
            }
        }
    }

    // ---------------------------------------------------------------
    // Version stamp + migration (asal check_config_version / migrate_config)
    // ---------------------------------------------------------------

    /**
     * Asal `read_config_version_stamp` — (fileVersion, stamp).
     * File na ho toh (latest, latest) asal deta hai; Android par
     * khaali store = bilkul nayi sthaapna, wahi vyavhaar.
     */
    @Synchronized
    fun readConfigVersionStamp(): Pair<Int, Int?> {
        val stored = backing.read()
        if (stored.isNullOrBlank()) {
            return ConfigDefaults.LATEST_CONFIG_VERSION to ConfigDefaults.LATEST_CONFIG_VERSION
        }
        val raw = rawConfig()
        if (!raw.containsKey("_config_version")) return ConfigDefaults.LATEST_CONFIG_VERSION to null
        return ConfigDefaults.LATEST_CONFIG_VERSION to
            ConfigMigrations.coerceConfigVersion(raw["_config_version"])
    }

    /** Asal `check_config_version`. */
    @Synchronized
    fun checkConfigVersion(): ConfigVersionStatus {
        val (latest, stamp) = readConfigVersionStamp()
        val stored = backing.read()
        if (stored.isNullOrBlank()) {
            return ConfigVersionStatus(latest, latest, needsMigration = false, isUnversionedCurrent = false)
        }
        if (stamp == null) {
            return ConfigVersionStatus(0, latest, needsMigration = false, isUnversionedCurrent = true)
        }
        return ConfigVersionStatus(
            currentVersion = stamp,
            latestVersion = latest,
            needsMigration = stamp < latest,
            isUnversionedCurrent = false
        )
    }

    /**
     * Asal `get_missing_config_fields` — DEFAULT_CONFIG ke woh
     * patte jo merged config me nahi hain (display ke liye).
     */
    @Synchronized
    fun missingConfigFields(): List<String> {
        val merged = load()
        val missing = ArrayList<String>()
        collectMissing(ConfigDefaults.DEFAULT_CONFIG, merged, "", missing)
        return missing
    }

    private fun collectMissing(
        defaults: JsonObject,
        config: JsonObject,
        prefix: String,
        out: MutableList<String>
    ) {
        for ((key, value) in defaults) {
            if (key.startsWith("_")) continue
            val path = if (prefix.isEmpty()) key else "$prefix.$key"
            if (key !in config) {
                out.add(path)
            } else if (value is JsonObject) {
                val child = config[key]
                if (child is JsonObject) collectMissing(value, child, path, out)
            }
        }
    }

    /**
     * Asal `migrate_config` (gair-interactive roop) — purani
     * config ko naye schema par le aao.
     *
     * - Kharab stored JSON: migration rukta hai, chetaavni
     *   milti hai, data bilkul nahi chhuta.
     * - Stamp [ConfigMigrations.SUPPORT_FLOOR_VERSION] se
     *   neeche: file nahi chhuti (asal haath se theek karne ko
     *   kehta hai) — error me wajah milti hai.
     * - Aakhir me `_config_version` taaza stamp lagta hai aur
     *   ghayab fields ki soochi [MigrationResults.configAdded]
     *   me milti hai.
     */
    @Synchronized
    fun migrateConfig(): MigrationResults {
        val results = MigrationResults()
        if (!storedConfigReadable()) {
            results.errors.add(
                "Stored config could not be read; migration skipped and " +
                    "nothing was changed."
            )
            return results
        }
        val raw = rawConfig()
        val hasStamp = raw.containsKey("_config_version")
        val stamp = if (hasStamp) {
            ConfigMigrations.coerceConfigVersion(raw["_config_version"])
        } else {
            null
        }
        if (stamp != null && stamp in 1 until ConfigMigrations.SUPPORT_FLOOR_VERSION) {
            results.errors.add(
                "Config version $stamp is older than the supported floor " +
                    "(v${ConfigMigrations.SUPPORT_FLOOR_VERSION}). The config " +
                    "was left untouched; it needs manual repair."
            )
            return results
        }
        val store = MigrationStore(raw) { updated ->
            saveRawConfig(updated, stripDefaults = true)
        }
        ConfigMigrations.runMigrations(
            store,
            installedUserPlugins = { emptyList() },
            curatorLogsDir = filesDir?.let { File(it, "logs/curator") }
        )
        results.migrationsApplied.addAll(store.results.migrationsApplied)
        results.warnings.addAll(store.results.warnings)
        results.errors.addAll(store.results.errors)
        results.migrated = store.results.migrated
        // Taaza stamp + aakhri save (asal migrate_config aakhir
        // me hamesha stamp lagata hai)
        val stamped = store.raw.plusEntry(
            "_config_version", JsonPrimitive(ConfigDefaults.LATEST_CONFIG_VERSION)
        )
        saveRawConfig(stamped, stripDefaults = true)
        results.configAdded.addAll(missingConfigFields())
        notifyListeners("*")
        return results
    }

    /**
     * App shuru hone par ek baar: migration ki zaroorat ho toh
     * chalao. Nayi sthaapna (khaali store) par sirf stamp lagta
     * hai — koi default user ki file me NAHI ghusta.
     */
    @Synchronized
    fun ensureMigrated() {
        val stored = backing.read()
        if (stored.isNullOrBlank()) {
            val stamped = JsonObject(
                mapOf("_config_version" to JsonPrimitive(ConfigDefaults.LATEST_CONFIG_VERSION))
            )
            saveRawConfig(stamped)
            return
        }
        val status = checkConfigVersion()
        val raw = rawConfig()
        val legacyNeedsRun = status.isUnversionedCurrent && hasLegacyKeys(raw)
        if (status.needsMigration || legacyNeedsRun) {
            migrateConfig()
        }
    }

    /** Bina stamp wali file me purani shaklein hain kya (legacy kadam chalane ke liye). */
    private fun hasLegacyKeys(raw: JsonObject): Boolean {
        if (raw["custom_providers"] is JsonArray) return true
        val stt = raw["stt"] as? JsonObject
        if (stt?.get("model") is JsonPrimitive) return true
        val security = raw["security"] as? JsonObject
        if (security != null && security.keys.any { it.startsWith("tirith_") }) return true
        val delegation = raw["delegation"] as? JsonObject
        if (delegation != null && "max_async_children" in delegation) return true
        return false
    }
}
