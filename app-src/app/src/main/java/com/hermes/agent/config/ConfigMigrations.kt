package com.hermes.agent.config

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import com.hermes.agent.config.ConfigTree.plusEntry
import com.hermes.agent.config.ConfigTree.stringOrNull

/**
 * Config migrations — PARITY_LIST §4 (asal
 * `hermes_cli/config_migrations.py` ka Kotlin roop).
 *
 * Neeyam (asal ke pakke):
 * - Har step RAW user config par chalta hai aur har step ke
 *   baad save hota hai (asal `_persist_migration`): save
 *   default-strip ke saath hota hai, par step ke samay maujood
 *   har spasht (explicit) user value surakshit rehti hai —
 *   migration user ki pasand KABHI nahi kuchalti.
 * - Ek step fail ho toh chetaavni ke saath chhod diya jata hai
 *   aur seedhi (ladder) aage badhti hai (asal ka vyavhaar).
 * - Bina stamp wali (unversioned) file par sirf
 *   [LEGACY_KEY_STEPS] chalte hain — naye defaults seed nahi
 *   hote, taaki kabhi-config-na-chalane wale user ki file par
 *   zabardasti ke badlaav na hon.
 * - Stamp 12 se neeche ho toh file bilkul nahi chhui jaati
 *   ([SUPPORT_FLOOR_VERSION]) — asal use haath se theek karne
 *   ko kehta hai.
 *
 * Android par na-maujood kadam (imaandaari se chhode gaye):
 * - v13 (.env saafai): Android par .env file hoti hi nahi;
 *   credentials Keystore me rehte hain.
 * - v34 (personality catalog reset): personality ka catalog
 *   aur uska render config-layer ke bahar hai (PersonaManager);
 *   aadha port user ke persona text ko bigaad sakta tha.
 * - v41 (SOUL.md dobara likhna): multi-profile file kaam;
 *   Android app ek-profile hai, SOUL PersonaManager ke paas hai.
 * - v45 (platform_toolsets me connections jodna): toolset
 *   catalogs (§6) par nirbhar hai; waha banega.
 * v49 ka sirf config hissa port hai (.env hissa nahi).
 * v21 ka "installed user plugins" srot Android par khaali hai
 * (user plugin directory nahi; plugins bundled Kotlin hain) —
 * srot badla ja sakta hai (parameter), default khaali.
 * v23 ka logs/curator directory filesDir ke neeche banta hai.
 */

/** Asal `MigrationResults` (config_migrations.py). */
class MigrationResults {
    val migrationsApplied: MutableList<String> = ArrayList()
    val configAdded: MutableList<String> = ArrayList()
    val warnings: MutableList<String> = ArrayList()
    val errors: MutableList<String> = ArrayList()
    var migrated: Boolean = false
}

/**
 * Migration ke dauran ka kaam-kaaj store: mojooda raw tree +
 * persist callback (jo default-strip save karta hai).
 */
class MigrationStore(
    initialRaw: JsonObject,
    private val persistFn: (JsonObject) -> Unit
) {
    var raw: JsonObject = initialRaw
    val results: MigrationResults = MigrationResults()

    /** Asal `_persist_migration` — mojooda raw ko surakshit save karo. */
    fun persist() {
        persistFn(raw)
    }
}

object ConfigMigrations {

    /** Asal `SUPPORT_FLOOR_VERSION` — isse purani stamp wali file nahi chhui jaati. */
    const val SUPPORT_FLOOR_VERSION: Int = 12

    /** Asal `LEGACY_KEY_STEPS` — bina stamp wali file par sirf yahi chalte hain. */
    val LEGACY_KEY_STEPS: Set<Int> = setOf(12, 14, 16, 17, 29, 33, 38, 39, 42, 43, 46, 50)

    /** Asal `_coerce_config_version` (config_version_stamp.py). */
    fun coerceConfigVersion(value: JsonElement?): Int {
        if (value == null || value == JsonNull) return 0
        if (value is JsonPrimitive && !value.isString && value.booleanOrNull != null) return 0
        val parsed: Int? = when {
            value is JsonPrimitive && value.isString -> value.content.trim().toIntOrNull()
            value is JsonPrimitive -> value.longOrNull?.let {
                if (it in -2147483648L..2147483647L) it.toInt() else null
            }
            else -> null
        }
        return (parsed ?: 0).coerceAtLeast(0)
    }

    // ---------------------------------------------------------------
    // Chhote madadgaar (asal _rewrite_key / _rewrite_stale_default)
    // ---------------------------------------------------------------

    private fun isNumber(value: JsonElement?): Boolean {
        val p = value as? JsonPrimitive ?: return false
        return !p.isString && p.booleanOrNull == null
    }

    private fun positiveLong(value: JsonElement?): Long? {
        if (!isNumber(value)) return null
        val l = (value as JsonPrimitive).longOrNull ?: return null
        return if (l > 0) l else null
    }

    /**
     * Asal `_rewrite_key` — ek section key ko tab badlo jab
     * [match] sach ho. [newValue] null = key hatao.
     * @return badlaav hua ya nahi
     */
    fun rewriteKey(
        store: MigrationStore,
        sectionName: String,
        key: String,
        match: (JsonElement?) -> Boolean,
        newValue: JsonElement?,
        extraGuard: ((JsonObject) -> Boolean)? = null,
        createSection: Boolean = false
    ): Boolean {
        val raw = store.raw
        val section = raw[sectionName] as? JsonObject ?: return false
        if (key !in section && !createSection) return false
        val current = section[key]
        if (!match(current)) return false
        if (extraGuard != null && !extraGuard(raw)) return false
        val newSection = LinkedHashMap(section)
        if (newValue == null) newSection.remove(key) else newSection[key] = newValue
        store.raw = raw.plusEntry(sectionName, JsonObject(newSection))
        store.persist()
        return true
    }

    /**
     * Asal `_rewrite_stale_default` — sirf tab badlo jab value
     * ABHI BHI purana default hai (user ki pasand kabhi nahi).
     */
    fun rewriteStaleDefault(
        store: MigrationStore,
        sectionName: String,
        key: String,
        oldDefault: JsonElement,
        newDefault: JsonElement
    ): Boolean {
        return rewriteKey(
            store, sectionName, key,
            match = { current ->
                current != null && ConfigTree.looseEquals(current, oldDefault) &&
                    !ConfigTree.looseEquals(current, newDefault)
            },
            newValue = newDefault
        )
    }

    /** Ek section key hatao (agar hai toh), save ke saath. */
    fun deleteSectionKey(store: MigrationStore, sectionName: String, key: String): Boolean {
        val raw = store.raw
        val section = raw[sectionName] as? JsonObject ?: return false
        if (key !in section) return false
        val newSection = LinkedHashMap(section)
        newSection.remove(key)
        store.raw = raw.plusEntry(sectionName, JsonObject(newSection))
        store.persist()
        return true
    }

    /** Section key sirf tab hatao jab uski value [expected] ke barabar ho. */
    fun deleteSectionKeyIfEquals(
        store: MigrationStore,
        sectionName: String,
        key: String,
        expected: JsonElement
    ): Boolean {
        val section = store.raw[sectionName] as? JsonObject ?: return false
        val current = section[key] ?: return false
        if (!ConfigTree.looseEquals(current, expected)) return false
        return deleteSectionKey(store, sectionName, key)
    }

    // ---------------------------------------------------------------
    // v12 — custom_providers (list) → providers (dict)
    // ---------------------------------------------------------------

    /** Asal `_kebab_provider_key`. */
    fun kebabProviderKey(name: String): String {
        val lowered = name.trim().lowercase()
        val sb = StringBuilder()
        var lastDash = true // shuru me dash nahi chahiye
        for (ch in lowered) {
            if (ch.isLetterOrDigit()) {
                sb.append(ch)
                lastDash = false
            } else if (!lastDash) {
                sb.append('-')
                lastDash = true
            }
        }
        return sb.toString().trim('-')
    }

    /** Asal `_canonical_transport`. */
    fun canonicalTransport(mode: String?): String? {
        val m = mode?.trim()?.lowercase().orEmpty()
        if (m.isEmpty()) return null
        return when (m) {
            "openai", "openai_chat", "openai-chat", "chat-completions",
            "chatcompletions", "chat_completions" -> "chat_completions"
            "responses", "openai_responses", "openai-responses",
            "codex_responses" -> "codex_responses"
            "anthropic", "anthropic_messages" -> "anthropic_messages"
            else -> m
        }
    }

    private val modelCatalogSentinels =
        setOf("__discovered_model_catalog__", "__explicit_model_allowlist__")

    /** Asal `_normalize_provider_models` → (models map, discovered flag). */
    fun normalizeProviderModels(rawModels: JsonElement?): Pair<JsonObject, Boolean> {
        val out = LinkedHashMap<String, JsonElement>()
        var discovered = false
        when (rawModels) {
            is JsonObject -> {
                discovered = modelCatalogSentinels.first() in rawModels
                for ((modelId, meta) in rawModels) {
                    if (modelId in modelCatalogSentinels) continue
                    if (meta is JsonObject) {
                        val entry = LinkedHashMap(meta)
                        val name = entry["name"].stringOrNull()
                            ?: entry["model"].stringOrNull()
                            ?: modelId
                        entry["name"] = JsonPrimitive(name)
                        if ("id" !in entry) entry["id"] = JsonPrimitive(modelId)
                        val ctx = entry["context_length"]
                        if (positiveLong(ctx) == null) entry.remove("context_length")
                        out[modelId] = JsonObject(entry)
                    } else {
                        val label = meta.stringOrNull()?.takeIf { it.isNotEmpty() } ?: modelId
                        out[modelId] = ConfigTree.obj("id" to modelId, "name" to label)
                    }
                }
            }
            is JsonArray -> {
                for (item in rawModels) {
                    var id: String? = null
                    var name: String? = null
                    var contextLength: JsonElement? = null
                    when (item) {
                        is JsonPrimitive -> {
                            if (item.isString && item.content.isNotEmpty()) {
                                id = item.content
                                name = item.content
                            }
                        }
                        is JsonObject -> {
                            id = item["id"].stringOrNull() ?: item["name"].stringOrNull()
                            name = item["name"].stringOrNull() ?: id
                            contextLength = item["context_length"]
                        }
                        else -> Unit
                    }
                    val modelId = id?.takeIf { it.isNotEmpty() } ?: continue
                    val entry = LinkedHashMap<String, JsonElement>()
                    entry["id"] = JsonPrimitive(modelId)
                    entry["name"] = JsonPrimitive(name ?: modelId)
                    if (positiveLong(contextLength) != null) {
                        entry["context_length"] = contextLength!!
                    }
                    out[modelId] = JsonObject(entry)
                }
            }
            else -> Unit
        }
        return JsonObject(out) to discovered
    }

    private fun firstNonBlankString(entry: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val value = entry[key].stringOrNull()?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    /** Asal `_migrate_custom_providers_to_providers` (v12). */
    fun migrateCustomProvidersToProviders(store: MigrationStore) {
        val raw = store.raw
        val legacy = raw["custom_providers"] as? JsonArray ?: return
        if (legacy.isEmpty()) return
        val providers = LinkedHashMap<String, JsonElement>()
        (raw["providers"] as? JsonObject)?.let { providers.putAll(it) }
        var migratedAny = false
        for (item in legacy) {
            if (item !is JsonObject) continue
            val baseUrl = firstNonBlankString(item, "base_url", "url", "api") ?: continue
            val isPlaceholder = baseUrl.contains("{") || baseUrl.contains("}")
            if (!isPlaceholder) {
                val valid = try {
                    val uri = java.net.URI(baseUrl)
                    !uri.scheme.isNullOrEmpty() && !uri.host.isNullOrEmpty()
                } catch (_: Exception) {
                    false
                }
                if (!valid) continue
            }
            var name = item["name"].stringOrNull()?.trim().orEmpty()
            if (name.isEmpty()) {
                name = try {
                    java.net.URI(baseUrl).host ?: ""
                } catch (_: Exception) {
                    ""
                }
                if (name.isEmpty()) continue
            }
            var key = kebabProviderKey(name)
            if (key.isEmpty()) key = "provider"
            if (key in providers) {
                var suffix = 2
                while ("$key-$suffix" in providers) suffix++
                key = "$key-$suffix"
            }
            val entry = LinkedHashMap<String, JsonElement>()
            entry["api"] = JsonPrimitive(baseUrl)
            val displayName = name.trim()
            if (displayName.isNotEmpty() && displayName != key) {
                entry["name"] = JsonPrimitive(displayName)
            }
            val apiKey = item["api_key"].stringOrNull()
            if (!apiKey.isNullOrEmpty() && apiKey != "no-key" && apiKey != "no-key-required") {
                entry["api_key"] = JsonPrimitive(apiKey)
            }
            item["key_env"].stringOrNull()?.takeIf { it.isNotEmpty() }?.let {
                entry["key_env"] = JsonPrimitive(it)
            }
            item["key_cmd"]?.takeIf { it != JsonNull }?.let { entry["key_cmd"] = it }
            val (models, discovered) = normalizeProviderModels(item["models"])
            if (models.isNotEmpty()) entry["models"] = models
            if (discovered) entry["models_discovered"] = JsonPrimitive(true)
            positiveLong(item["context_length"])?.let {
                entry["context_length"] = JsonPrimitive(it)
            }
            val rateLimit = item["rate_limit_delay"]
            if (isNumber(rateLimit)) {
                val asDouble = (rateLimit as JsonPrimitive).doubleOrNullSafe()
                if (asDouble != null && asDouble >= 0) entry["rate_limit_delay"] = rateLimit
            }
            (item["discover_models"] as? JsonPrimitive)?.let {
                if (it.booleanOrNull != null) entry["discover_models"] = it
            }
            (item["extra_body"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let {
                entry["extra_body"] = it
            }
            (item["extra_headers"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let {
                entry["extra_headers"] = it
            }
            (item["session_affinity_header"] as? JsonPrimitive)?.let {
                if (it.booleanOrNull != null) entry["session_affinity_header"] = it
            }
            item["ssl_ca_cert"].stringOrNull()?.takeIf { it.isNotEmpty() }?.let {
                entry["ssl_ca_cert"] = JsonPrimitive(it)
            }
            (item["ssl_verify"] as? JsonPrimitive)?.let {
                if (it.booleanOrNull != null || it.isString) entry["ssl_verify"] = it
            }
            item["catalog_provider"].stringOrNull()?.takeIf { it.isNotEmpty() }?.let {
                entry["catalog_provider"] = JsonPrimitive(it)
            }
            item["model"].stringOrNull()?.takeIf { it.isNotEmpty() }?.let {
                entry["default_model"] = JsonPrimitive(it)
            }
            canonicalTransport(item["api_mode"].stringOrNull())?.let {
                entry["transport"] = JsonPrimitive(it)
            }
            providers[key] = JsonObject(entry)
            migratedAny = true
        }
        if (!migratedAny) return
        store.raw = raw.plusEntry("providers", JsonObject(providers))
        store.persist()
    }

    /** JsonPrimitive ka double roop (string/bool par null). */
    private fun JsonPrimitive.doubleOrNullSafe(): Double? {
        if (isString) return null
        if (booleanOrNull != null) return null
        return try {
            content.toDouble()
        } catch (_: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------
    // v14 — stt.model (flat) → stt.<provider>.model
    // ---------------------------------------------------------------

    /** Asal `_LOCAL_WHISPER_MODELS`. */
    val LOCAL_WHISPER_MODELS: Set<String> = setOf(
        "tiny", "tiny.en", "base", "base.en", "small", "small.en",
        "medium", "medium.en", "large", "large-v1", "large-v2",
        "large-v3", "large-v3-turbo", "turbo"
    )

    /** Asal `_migrate_stt_model_to_provider_key` (v14). */
    fun migrateSttModelToProviderKey(store: MigrationStore) {
        val raw = store.raw
        val stt = raw["stt"] as? JsonObject ?: return
        val flat = stt["model"]
        if (flat !is JsonPrimitive || !flat.isString) return
        val flatModel = flat.content
        val providerName = stt["provider"].stringOrNull()?.takeIf { it.isNotEmpty() } ?: "local"
        val existingBlock = stt[providerName] as? JsonObject
        if (existingBlock != null) {
            val existingModel = existingBlock["model"]
            if (existingModel != null && existingModel != JsonNull) return
        }
        val newStt = LinkedHashMap(stt)
        newStt.remove("model")
        if (providerName == "local") {
            if (flatModel in LOCAL_WHISPER_MODELS) {
                val localBlock = LinkedHashMap(existingBlock ?: emptyMap())
                localBlock["model"] = JsonPrimitive(flatModel)
                newStt[providerName] = JsonObject(localBlock)
            }
        } else {
            val block = LinkedHashMap(existingBlock ?: emptyMap())
            block["model"] = JsonPrimitive(flatModel)
            newStt[providerName] = JsonObject(block)
        }
        store.raw = raw.plusEntry("stt", JsonObject(newStt))
        store.persist()
    }

    // ---------------------------------------------------------------
    // v16 — display.tool_progress_overrides → display.platforms.<p>.tool_progress
    // ---------------------------------------------------------------

    /** Asal `_migrate_display_tool_progress_overrides` (v16; purani key nahi hat ti). */
    fun migrateDisplayToolProgressOverrides(store: MigrationStore) {
        val raw = store.raw
        val display = raw["display"] as? JsonObject ?: return
        val overrides = display["tool_progress_overrides"] as? JsonObject ?: return
        if (overrides.isEmpty()) return
        val platforms = LinkedHashMap<String, JsonElement>()
        (display["platforms"] as? JsonObject)?.let { platforms.putAll(it) }
        var changed = false
        for ((platform, mode) in overrides) {
            if (mode !is JsonPrimitive || !mode.isString) continue
            val entry = LinkedHashMap<String, JsonElement>()
            (platforms[platform] as? JsonObject)?.let { entry.putAll(it) }
            if ("tool_progress" in entry) continue
            entry["tool_progress"] = mode
            platforms[platform] = JsonObject(entry)
            changed = true
        }
        if (!changed) return
        val newDisplay = LinkedHashMap(display)
        newDisplay["platforms"] = JsonObject(platforms)
        store.raw = raw.plusEntry("display", JsonObject(newDisplay))
        store.persist()
    }

    // ---------------------------------------------------------------
    // v17 — compression.summary_* → auxiliary.compression.*
    // ---------------------------------------------------------------

    /** Asal `_migrate_compression_summary_to_auxiliary` (v17). */
    fun migrateCompressionSummaryToAuxiliary(store: MigrationStore) {
        val raw = store.raw
        val compression = raw["compression"] as? JsonObject ?: return
        val suffixes = listOf("model", "provider", "base_url")
        val present = suffixes.filter { "summary_$it" in compression }
        if (present.isEmpty()) return
        val legacyValues = LinkedHashMap<String, JsonElement>()
        for (suffix in suffixes) {
            val value = compression["summary_$suffix"]
            if (value != null && value != JsonNull) legacyValues[suffix] = value
        }
        val newCompression = LinkedHashMap(compression)
        for (suffix in present) newCompression.remove("summary_$suffix")
        var newRaw = raw.plusEntry("compression", JsonObject(newCompression))
        val auxiliary = newRaw["auxiliary"] as? JsonObject
        val auxCompression = LinkedHashMap<String, JsonElement>()
        (auxiliary?.get("compression") as? JsonObject)?.let { auxCompression.putAll(it) }
        for ((suffix, value) in legacyValues) {
            val text = value.stringOrNull()
            if (text.isNullOrEmpty() || text.trim().lowercase() == "auto") continue
            val existing = auxCompression[suffix].stringOrNull()
            if (!existing.isNullOrEmpty() && existing.trim().lowercase() != "auto") continue
            auxCompression[suffix] = value
        }
        val newAuxiliary = LinkedHashMap<String, JsonElement>()
        auxiliary?.let { newAuxiliary.putAll(it) }
        newAuxiliary["compression"] = JsonObject(auxCompression)
        newRaw = newRaw.plusEntry("auxiliary", JsonObject(newAuxiliary))
        store.raw = newRaw
        store.persist()
    }

    // ---------------------------------------------------------------
    // v21 — plugins opt-in (enabled list seed)
    // ---------------------------------------------------------------

    /** Asal `_migrate_plugins_to_opt_in` (v21). */
    fun migratePluginsToOptIn(store: MigrationStore, installedUserPlugins: () -> List<String>) {
        val raw = store.raw
        val plugins = raw["plugins"] as? JsonObject
        if (plugins != null && "enabled" in plugins) return
        val installed = installedUserPlugins()
        if (installed.isEmpty()) return
        val disabled = ((plugins?.get("disabled")) as? JsonArray)
            ?.mapNotNull { it.stringOrNull() }?.toSet() ?: emptySet()
        val enabled = installed.filter { it !in disabled }
        val newPlugins = LinkedHashMap<String, JsonElement>()
        plugins?.let { newPlugins.putAll(it) }
        newPlugins["enabled"] = JsonArray(enabled.map { JsonPrimitive(it) })
        store.raw = raw.plusEntry("plugins", JsonObject(newPlugins))
        store.persist()
    }

    // ---------------------------------------------------------------
    // v23 — curator + auxiliary.curator ke ghayab default patte seed
    // ---------------------------------------------------------------

    /** Asal `_migrate_seed_curator_defaults` (v23). */
    fun migrateSeedCuratorDefaults(store: MigrationStore, curatorLogsDir: File?) {
        var raw = store.raw
        var changed = false
        val curatorDefaults = ConfigTree.getNested(
            ConfigDefaults.DEFAULT_CONFIG, listOf("curator")
        ) as? JsonObject
        val auxCuratorDefaults = ConfigTree.getNested(
            ConfigDefaults.DEFAULT_CONFIG, listOf("auxiliary", "curator")
        ) as? JsonObject
        if (curatorDefaults != null) {
            val curator = raw["curator"] as? JsonObject
            if (curator == null || curatorDefaults.keys.any { it !in curator }) {
                val merged = LinkedHashMap<String, JsonElement>()
                for ((k, v) in curatorDefaults) merged[k] = ConfigTree.deepCopy(v)
                curator?.let { merged.putAll(it) }
                raw = raw.plusEntry("curator", JsonObject(merged))
                changed = true
            }
        }
        if (auxCuratorDefaults != null) {
            val auxiliary = raw["auxiliary"] as? JsonObject
            val auxCurator = auxiliary?.get("curator") as? JsonObject
            if (auxCurator == null || auxCuratorDefaults.keys.any { it !in auxCurator }) {
                val merged = LinkedHashMap<String, JsonElement>()
                for ((k, v) in auxCuratorDefaults) merged[k] = ConfigTree.deepCopy(v)
                auxCurator?.let { merged.putAll(it) }
                val newAuxiliary = LinkedHashMap<String, JsonElement>()
                auxiliary?.let { newAuxiliary.putAll(it) }
                newAuxiliary["curator"] = JsonObject(merged)
                raw = raw.plusEntry("auxiliary", JsonObject(newAuxiliary))
                changed = true
            }
        }
        if (changed) {
            store.raw = raw
            store.persist()
        }
        if (curatorLogsDir != null) {
            try {
                curatorLogsDir.mkdirs()
            } catch (_: Exception) {
                // Directory na bane toh migration nahi rukta (asal bhi ignore karta hai).
            }
        }
    }

    // ---------------------------------------------------------------
    // v29 — memory/skills write_mode → write_approval (bool)
    // ---------------------------------------------------------------

    /** Asal `_migrate_write_mode_to_approval` (v29). */
    fun migrateWriteModeToApproval(store: MigrationStore) {
        var raw = store.raw
        var changed = false
        for (sectionName in listOf("memory", "skills")) {
            val section = raw[sectionName] as? JsonObject ?: continue
            if ("write_mode" !in section) continue
            val mode = section["write_mode"]
            val newSection = LinkedHashMap(section)
            newSection.remove("write_mode")
            newSection["write_approval"] = JsonPrimitive(mode.stringOrNull() == "approve")
            raw = raw.plusEntry(sectionName, JsonObject(newSection))
            changed = true
        }
        if (changed) {
            store.raw = raw
            store.persist()
        }
    }

    // ---------------------------------------------------------------
    // v33 — delegation.max_async_children → max_concurrent_children (fold)
    // ---------------------------------------------------------------

    /** Asal `_migrate_fold_delegation_async_cap` (v33). */
    fun migrateFoldDelegationAsyncCap(store: MigrationStore) {
        val raw = store.raw
        val delegation = raw["delegation"] as? JsonObject ?: return
        if ("max_async_children" !in delegation) return
        val newDelegation = LinkedHashMap(delegation)
        val legacy = newDelegation.remove("max_async_children")
        val legacyInt = if (isNumber(legacy)) (legacy as JsonPrimitive).longOrNull else null
        if (legacyInt != null) {
            val current = newDelegation["max_concurrent_children"]
            val currentInt = if (isNumber(current)) (current as JsonPrimitive).longOrNull else null
            newDelegation["max_concurrent_children"] =
                JsonPrimitive(if (currentInt != null) maxOf(legacyInt, currentInt) else legacyInt)
        }
        store.raw = raw.plusEntry("delegation", JsonObject(newDelegation))
        store.persist()
    }

    // ---------------------------------------------------------------
    // v38 — plugins.enabled se legacy relay naam hatao
    // ---------------------------------------------------------------

    private val legacyRelayPluginKeys = setOf("nemo_relay", "observability/nemo_relay")

    /** Asal `_migrate_remove_legacy_relay_plugin` (v38). */
    fun migrateRemoveLegacyRelayPlugin(store: MigrationStore) {
        val raw = store.raw
        val plugins = raw["plugins"] as? JsonObject ?: return
        val enabled = plugins["enabled"] as? JsonArray ?: return
        if (enabled.none { it.stringOrNull() in legacyRelayPluginKeys }) return
        val kept = enabled.filter { it.stringOrNull() !in legacyRelayPluginKeys }
        val newPlugins = LinkedHashMap(plugins)
        newPlugins["enabled"] = JsonArray(kept)
        store.raw = raw.plusEntry("plugins", JsonObject(newPlugins))
        store.persist()
    }

    // ---------------------------------------------------------------
    // v39 — retired 'bfl' toolset hatao
    // ---------------------------------------------------------------

    /** Asal `_migrate_strip_retired_bfl_toolset` (v39). */
    fun migrateStripRetiredBflToolset(store: MigrationStore) {
        var raw = store.raw
        var changed = false
        for (key in listOf("platform_toolsets", "known_builtin_toolsets")) {
            val value = raw[key] as? JsonArray ?: continue
            if (value.none { it.stringOrNull() == "bfl" }) continue
            raw = raw.plusEntry(key, JsonArray(value.filter { it.stringOrNull() != "bfl" }))
            changed = true
        }
        if (changed) {
            store.raw = raw
            store.persist()
        }
    }

    // ---------------------------------------------------------------
    // v40 — model_catalog.ttl_hours (== 1) hatao
    // ---------------------------------------------------------------

    /** Asal `_migrate_remove_model_catalog_ttl_hours` (v40). */
    fun migrateRemoveModelCatalogTtlHours(store: MigrationStore) {
        val raw = store.raw
        val catalog = raw["model_catalog"] as? JsonObject ?: return
        if ("ttl_minutes" in catalog) return
        val ttl = catalog["ttl_hours"] ?: return
        if (!ConfigTree.looseEquals(ttl, JsonPrimitive(1))) return
        val newCatalog = LinkedHashMap(catalog)
        newCatalog.remove("ttl_hours")
        store.raw = raw.plusEntry("model_catalog", JsonObject(newCatalog))
        store.persist()
    }

    // ---------------------------------------------------------------
    // v46 — mcp_servers.*.disabled → enabled: false
    // ---------------------------------------------------------------

    /** Asal `_migrate_mcp_disabled_to_enabled` (v46). */
    fun migrateMcpDisabledToEnabled(store: MigrationStore) {
        val raw = store.raw
        val servers = raw["mcp_servers"] as? JsonObject ?: return
        var changed = false
        val newServers = LinkedHashMap(servers)
        for ((name, entry) in servers) {
            if (entry !is JsonObject) continue
            if (!ConfigTree.truthy(entry["disabled"])) continue
            val newEntry = LinkedHashMap(entry)
            newEntry.remove("disabled")
            newEntry["enabled"] = JsonPrimitive(false)
            newServers[name] = JsonObject(newEntry)
            changed = true
        }
        if (!changed) return
        store.raw = raw.plusEntry("mcp_servers", JsonObject(newServers))
        store.persist()
    }

    // ---------------------------------------------------------------
    // v48 — purane sandbox image defaults hatao
    // ---------------------------------------------------------------

    /** Asal `_migrate_sandbox_image_defaults` (v48). */
    fun migrateSandboxImageDefaults(store: MigrationStore) {
        val raw = store.raw
        val terminal = raw["terminal"] as? JsonObject ?: return
        val newTerminal = LinkedHashMap(terminal)
        var changed = false
        for (key in listOf("docker_image", "modal_image", "daytona_image")) {
            val value = terminal[key].stringOrNull()
            if (value != null && value in ConfigDefaults.LEGACY_SANDBOX_IMAGES) {
                newTerminal.remove(key)
                changed = true
            }
        }
        val singularity = terminal["singularity_image"].stringOrNull()
        if (singularity != null &&
            ConfigDefaults.LEGACY_SANDBOX_IMAGES.any { singularity == "docker://$it" }
        ) {
            newTerminal.remove("singularity_image")
            changed = true
        }
        if (!changed) return
        store.raw = raw.plusEntry("terminal", JsonObject(newTerminal))
        store.persist()
    }

    // ---------------------------------------------------------------
    // v50 — security.tirith_* keys hatao
    // ---------------------------------------------------------------

    /** Asal `_migrate_remove_tirith_keys` (v50). */
    fun migrateRemoveTirithKeys(store: MigrationStore) {
        val raw = store.raw
        val security = raw["security"] as? JsonObject ?: return
        val keys = listOf("tirith_enabled", "tirith_path", "tirith_timeout", "tirith_fail_open")
        if (keys.none { it in security }) return
        val newSecurity = LinkedHashMap(security)
        for (key in keys) newSecurity.remove(key)
        store.raw = raw.plusEntry("security", JsonObject(newSecurity))
        store.persist()
    }

    // ---------------------------------------------------------------
    // Registry + seedhi (ladder)
    // ---------------------------------------------------------------

    /**
     * Asal `_MIGRATIONS` registry (port hue kadam). v13/v34/v41/v45
     * jaan-boojh kar nahi hain — file ke upar wajah likhi hai.
     */
    fun migrationSteps(
        installedUserPlugins: () -> List<String>,
        curatorLogsDir: File?
    ): Map<Int, (MigrationStore) -> Unit> = mapOf(
        12 to { s: MigrationStore -> migrateCustomProvidersToProviders(s) },
        14 to { s: MigrationStore -> migrateSttModelToProviderKey(s) },
        16 to { s: MigrationStore -> migrateDisplayToolProgressOverrides(s) },
        17 to { s: MigrationStore -> migrateCompressionSummaryToAuxiliary(s) },
        21 to { s: MigrationStore -> migratePluginsToOptIn(s, installedUserPlugins) },
        23 to { s: MigrationStore -> migrateSeedCuratorDefaults(s, curatorLogsDir) },
        25 to { s: MigrationStore ->
            rewriteStaleDefault(s, "model_catalog", "ttl_hours", JsonPrimitive(24), JsonPrimitive(1))
            Unit
        },
        29 to { s: MigrationStore -> migrateWriteModeToApproval(s) },
        31 to { s: MigrationStore ->
            rewriteKey(
                s, "agent", "verify_on_stop",
                match = { v: JsonElement? ->
                    v == null || v == JsonNull || v.stringOrNull() == "auto"
                },
                newValue = JsonPrimitive(false),
                createSection = true
            )
            Unit
        },
        32 to { s: MigrationStore ->
            rewriteKey(
                s, "agent", "verify_on_stop",
                match = { v: JsonElement? ->
                    v is JsonPrimitive && !v.isString && v.booleanOrNull == true
                },
                newValue = JsonPrimitive(false)
            )
            Unit
        },
        33 to { s: MigrationStore -> migrateFoldDelegationAsyncCap(s) },
        35 to { s: MigrationStore ->
            rewriteKey(
                s, "display", "background_process_notifications",
                match = { v: JsonElement? -> v.stringOrNull() == "all" },
                newValue = JsonPrimitive("concise")
            )
            Unit
        },
        36 to { s: MigrationStore ->
            rewriteStaleDefault(
                s, "delegation", "max_iterations", JsonPrimitive(50), JsonPrimitive(250)
            )
            Unit
        },
        37 to { s: MigrationStore ->
            rewriteStaleDefault(
                s, "delegation", "max_concurrent_children", JsonPrimitive(3), JsonPrimitive(10)
            )
            Unit
        },
        38 to { s: MigrationStore -> migrateRemoveLegacyRelayPlugin(s) },
        39 to { s: MigrationStore -> migrateStripRetiredBflToolset(s) },
        40 to { s: MigrationStore -> migrateRemoveModelCatalogTtlHours(s) },
        42 to { s: MigrationStore -> deleteSectionKey(s, "cron", "model_drift_guard"); Unit },
        43 to { s: MigrationStore ->
            deleteSectionKey(s, "gateway", "multiplex_profile_allowlist")
            Unit
        },
        44 to { s: MigrationStore ->
            rewriteStaleDefault(s, "curator", "stale_after_days", JsonPrimitive(30), JsonPrimitive(14))
            rewriteStaleDefault(s, "curator", "archive_after_days", JsonPrimitive(90), JsonPrimitive(30))
            Unit
        },
        46 to { s: MigrationStore -> migrateMcpDisabledToEnabled(s) },
        47 to { s: MigrationStore ->
            deleteSectionKeyIfEquals(s, "compression", "threshold_tokens", JsonPrimitive(256000))
            Unit
        },
        48 to { s: MigrationStore -> migrateSandboxImageDefaults(s) },
        49 to { s: MigrationStore ->
            val terminal = s.raw["terminal"] as? JsonObject
            if (terminal != null &&
                terminal["vercel_runtime"].stringOrNull() == ConfigDefaults.LEGACY_VERCEL_RUNTIME
            ) {
                deleteSectionKey(s, "terminal", "vercel_runtime")
            }
            Unit
        },
        50 to { s: MigrationStore -> migrateRemoveTirithKeys(s) }
    )

    /**
     * Asal seedhi chalao — [MigrationStore.raw] ko aage badhao.
     * Har step apna save khud karta hai (store.persist se);
     * fail step chetaavni ke saath chhod diya jata hai.
     */
    fun runMigrations(
        store: MigrationStore,
        installedUserPlugins: () -> List<String> = { emptyList() },
        curatorLogsDir: File? = null
    ) {
        val hasExplicitVersion = store.raw.containsKey("_config_version")
        val currentVersion = coerceConfigVersion(store.raw["_config_version"])
        val steps = migrationSteps(installedUserPlugins, curatorLogsDir)
        for ((target, fn) in steps.toSortedMap()) {
            if (target <= currentVersion) continue
            if (!hasExplicitVersion && target !in LEGACY_KEY_STEPS) continue
            try {
                fn(store)
                store.results.migrationsApplied.add("v$target")
                store.results.migrated = true
            } catch (e: Exception) {
                store.results.warnings.add(
                    "config migration to v$target failed and was skipped: ${e.message}"
                )
            }
        }
    }
}
