package com.hermes.agent.plugins

import com.hermes.agent.i18n.I18nLayers
import com.hermes.agent.i18n.LocaleMetadata
import com.hermes.agent.memory.MemoryProvider
import com.hermes.agent.memory.MemoryProviderRegistry
import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolRegistry
import java.io.File

/**
 * Plugin registry — PARITY_LIST §12 (🚫 #14 ka Android roop).
 *
 * Asal roop: `hermes_cli/plugins.py` ka PluginManager — woh
 * `plugins/<naam>/` folders scan karke har plugin ka `plugin.yaml`
 * manifest padhta hai, phir `__init__.py` import karke uska
 * `register(ctx)` chalata hai; plugin ctx se tools/hooks darj karta
 * hai. Sources ka kram hai (bundled → user → project → entrypoint) —
 * baad wala srot ek hi key par pehle wale ko hata sakta hai;
 * `plugins.disabled` wali rok hamesha jeet-ti hai.
 *
 * Android par Python plugin import chal hi nahi sakta — isliye yaha
 * usi design ka Kotlin roop hai:
 * - **Manifest** wahi hai ([PluginManifest] — naam, version, bayan,
 *   author, provides_tools/hooks, source, kind, key) — asal
 *   `plugin.yaml` ke fields hu-ba-hu.
 * - **Discovery/loading** compile-time hai: app ke andar bane hue
 *   plugin-roop hisse [bundledPluginManifests] me darj hain; app me
 *   shamil hona hi yaha ki allow-list hai (asal me bundled backend
 *   plugins bhi auto-load hote hain).
 * - Naya plugin kal ko Kotlin me likha jaye toh [HermesPlugin]
 *   banke `register(ctx)` se apne tools darj kar sakta hai —
 *   [PluginContext.registerTool] asal ctx ka wahi kaam hai.
 * - Rok (disabled) yaha bhi jeet-ti hai: [PluginRegistry.setDisabled]
 *   me aayi key wala plugin load nahi hota.
 *
 * Abhi darj plugin-roop hisse (jo native me asal me bane hain):
 * - teen model-provider plugins (`model-providers/` wale — profiles
 *   `providers/` registry me rehte hain, manifest yaha darj hai;
 *   asal PluginManager bhi model-provider manifests ko sirf
 *   introspection ke liye rakhta hai, import provider discovery
 *   karti hai)
 * - `image_gen` backend (tool: `image_generate`)
 * - `web/ddgs` backend (tools: `web_search`, `web_extract`)
 * - built-in memory provider (§3 contract ka default roop —
 *   manifest yaha darj hai; asal provider `memory/` package me
 *   MemoryProviderRegistry se judta hai, model-provider
 *   manifests wali hi tarah sirf introspection ke liye)
 *
 * Baaki plugin sansar (image/video providers, Kanban, Meet aadi)
 * PARITY_LIST §12 me 🔨 hai — bante jayenge toh yahi darj honge.
 */

/**
 * Plugin ka manifest — asal `plugin.yaml` (plugins_manifest.py ke
 * `PluginManifest`) ke mukhya fields.
 */
data class PluginManifest(
    /** Plugin ka naam (jaise "web-ddgs", "freellmapi-provider"). */
    val name: String,
    val version: String = "",
    val description: String = "",
    val author: String = "",
    /** Jin tools ka dawa yeh plugin karta hai (asal provides_tools). */
    val providesTools: List<String> = emptyList(),
    /** Jin hooks par yeh plugin chalta hai (asal provides_hooks). */
    val providesHooks: List<String> = emptyList(),
    /** Jin provider profiles ko yeh deta hai (model-provider plugins ke liye). */
    val providesProviders: List<String> = emptyList(),
    /** Jin memory providers ko yeh deta hai (memory-provider plugins ke liye — §3). */
    val providesMemoryProviders: List<String> = emptyList(),
    /**
     * Jin bhashao ke language packs yeh deta hai (§4 i18n —
     * asal `provides_locales`). Kotlin plugin apne packs
     * `register(ctx)` me [PluginContext.registerLocale] /
     * [PluginContext.registerLocaleDir] se khud darj karta
     * hai; yeh ghoshna ledger/introspection ke liye hai (asal
     * loader declarative roop me `locales/` dir scan karke
     * darj karta hai — Android par plugin ke paas koi path
     * nahi hota, isliye darj register() ke haath me hai).
     */
    val providesLocales: List<String> = emptyList(),
    /**
     * Per-bhasha `{endonym, rtl}` — asal `locale_metadata`
     * (§4 i18n). [PluginContext.registerLocaleDir] ko diye
     * gaye metadata ka manifest roop.
     */
    val localeMetadata: Map<String, LocaleMetadata> = emptyMap(),
    /** Srot: "bundled" (app ke saath) ya "runtime" (baad me darj). */
    val source: String = "bundled",
    /**
     * Plugin ki kism — asal kind: "standalone" | "backend" |
     * "exclusive" | "platform" | "model-provider".
     */
    val kind: String = "standalone",
    /**
     * Registry key — asal me path se banti hai (`image_gen/openai`
     * jaisi). Khaali ho toh [name] hi key hai.
     */
    val key: String = ""
) {
    /** Asal registry key (key khaali ho toh naam). */
    val registryKey: String
        get() = key.ifBlank { name }
}

/**
 * Load ke samay plugin ko mila hua haath — asal `PluginContext`.
 * Tool darj karna + memory provider darj karna (§3 — asal
 * `plugins/memory` loader ka `register(ctx)` se provider nikalna
 * yahi ka Android roop hai). Hook wala dispatch baad ke hisso
 * (§12 ke 🔨 plugins) ke saath aayega.
 */
class PluginContext internal constructor(
    private val toolRegistry: ToolRegistry,
    private val memoryProviders: MemoryProviderRegistry? = null,
    /** Darj karne wale plugin ka naam (locale packs ke `source` ke liye — asal ctx apna manifest jaanta hai). */
    private val pluginName: String = ""
) {
    /** Plugin apna tool darj kare (asal `ctx.register_tool()`). */
    fun registerTool(tool: ToolHandler) {
        toolRegistry.register(tool)
    }

    /** Pehle se darj tool dekho (plugin apna saathi dhoondh sake). */
    fun findTool(name: String): ToolHandler? = toolRegistry.find(name)

    /**
     * Plugin apna memory provider darj kare (§3 contract —
     * asal memory loader ka collector yahi kaam karta hai).
     * Registry na mili ho toh khabar chup-chaap gir jati hai
     * (purane load raaste par memory door band hai).
     */
    fun registerMemoryProvider(provider: MemoryProvider) {
        memoryProviders?.register(provider)
    }

    /**
     * Plugin apna language pack darj kare (§4 i18n — asal
     * `ctx.register_locale()`). [source] ek nested/flat
     * mapping hai (`dotted.key: text`); aadha catalog chalega,
     * baad wala darj key-by-key jeet-ta hai. [surface] `core`
     * (facade ka `t()`), `tui` ya `desktop` hai (renderer ko
     * `surfaceCatalog` se jaata hai). Darj i18n caches ko
     * reset karta hai; `display.language` kabhi nahi badalta.
     *
     * @return darj ki entry — [unregisterLocale] ke liye handle.
     * @throws IllegalArgumentException kharab id/surface par (asal ValueError).
     */
    fun registerLocale(
        lang: String,
        source: Map<String, Any?>,
        endonym: String? = null,
        rtl: Boolean = false,
        surface: String = I18nLayers.CORE_SURFACE
    ): I18nLayers.PackEntry {
        val messages = I18nLayers.loadLocaleSource(source)
        return I18nLayers.registerPack(
            lang, surface, messages,
            source = "plugin:$pluginName",
            endonym = endonym, rtl = rtl
        )
    }

    /**
     * [registerLocale] ka file wala roop — [file] ek locale
     * YAML hai (asal `register_locale` path input).
     *
     * @throws IllegalArgumentException kharab id/surface par;
     * file na mile ya kharab ho toh usi ki exception (asal
     * FileNotFoundError / ValueError).
     */
    fun registerLocale(
        lang: String,
        file: File,
        endonym: String? = null,
        rtl: Boolean = false,
        surface: String = I18nLayers.CORE_SURFACE
    ): I18nLayers.PackEntry {
        if (!file.isFile) {
            throw java.io.FileNotFoundException("locale file not found: $file")
        }
        val messages = I18nLayers.loadLocaleSource(file)
        return I18nLayers.registerPack(
            lang, surface, messages,
            source = "plugin:$pluginName",
            endonym = endonym, rtl = rtl
        )
    }

    /**
     * Asal `ctx.register_locale_dir()`: [dir] ke neeche har
     * `<lang>[.tui|.desktop].yaml` darj karo (pack ki
     * `locales/` dir). [metadata] ids ko `{endonym, rtl}`
     * deta hai. Ek kharab file warning ke saath chhodi jaati
     * hai taaki ek typo poore pack ko na gira de.
     *
     * @return darj hui entries (handles).
     */
    fun registerLocaleDir(
        dir: File,
        metadata: Map<String, LocaleMetadata> = emptyMap()
    ): List<I18nLayers.PackEntry> {
        val handles = ArrayList<I18nLayers.PackEntry>()
        for ((langId, surface, file) in I18nLayers.scanLocaleDir(dir)) {
            val meta = metadata[langId]
            try {
                handles.add(
                    registerLocale(
                        langId, file,
                        surface = surface,
                        endonym = meta?.endonym,
                        rtl = meta?.rtl ?: false
                    )
                )
            } catch (e: Exception) {
                android.util.Log.w(
                    "PluginContext",
                    "Plugin '$pluginName' locale file $file skipped: ${e.message}"
                )
            }
        }
        return handles
    }

    /** Ek locale darj hatao (asal handle release / `unregister_pack`) — pehle gaya ho toh false. */
    fun unregisterLocale(entry: I18nLayers.PackEntry): Boolean {
        return I18nLayers.unregisterPack(entry)
    }
}

/**
 * Asal plugin ka Kotlin roop — manifest + `register(ctx)`.
 * Bundled declarative hisso ke liye sirf manifest kaafi hai (unke
 * tools HermesApp seedha darj karta hai); naya swatantra plugin
 * is interface se aayega.
 */
interface HermesPlugin {
    val manifest: PluginManifest

    /** Load hone par apne hisse darj karo (asal `register(ctx)`). */
    fun register(ctx: PluginContext)
}

/**
 * Plugin registry — manifest ledger + load ki haalat.
 *
 * Asal PluginManager ki tarah: ek hi key dobara darj ho toh naya
 * wala jeet-ta hai (sroto ke kram ka roop); disabled key wala
 * plugin kabhi load nahi hota; har entry ki haalat (enabled /
 * loaded / galti) ledger me rehti hai — `plugins_list` tool aur
 * aage ki screens yahi dikhayengi.
 */
class PluginRegistry {
    /** Ledger ki ek entry — manifest + haalat. */
    data class Entry(
        val manifest: PluginManifest,
        /** Swatantra plugin ho toh uska object; declarative ho toh null. */
        val plugin: HermesPlugin?,
        /** Rok lagi hai ya nahi (disabled hamesha jeet-ta hai). */
        val enabled: Boolean,
        /** Load ho chuka hai ya nahi. */
        val loaded: Boolean,
        /** Load ki galti, ho toh (asal LoadedPlugin.error ki tarah). */
        val error: String? = null
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val disabledKeys = HashSet<String>()

    /**
     * Rok wali keys bado — asal `plugins.disabled` config. Rok
     * hamesha jeet-ti hai: roka hua plugin load nahi hoga, aur
     * pehle load ho chuka ho toh bhi `enabled` jhooth ho jayega.
     */
    @Synchronized
    fun setDisabled(keys: Set<String>) {
        disabledKeys.clear()
        for (key in keys) disabledKeys.add(key.trim().lowercase())
        // Ledger ki haalat taza karo (loaded purana rahega — asal me
        // bhi rok agle load par asar karti hai; yaha enabled saaf
        // dikhaya gaya hai taaki list jhooth na bole).
        for ((key, entry) in entries.toMap()) {
            val shouldEnable = key.lowercase() !in disabledKeys
            if (entry.enabled != shouldEnable) {
                entries[key] = entry.copy(enabled = shouldEnable)
            }
        }
    }

    /**
     * Sirf manifest darj karo (bundled declarative hisse — unke
     * asal hisse app me pehle se bane/wire hue hain). Ek hi key
     * dobara aaye toh naya manifest jeet-ta hai.
     */
    @Synchronized
    fun registerManifest(manifest: PluginManifest) {
        val key = manifest.registryKey
        val old = entries[key]
        entries[key] = Entry(
            manifest = manifest,
            plugin = old?.plugin,
            enabled = key.lowercase() !in disabledKeys,
            loaded = old?.loaded ?: false,
            error = old?.error
        )
    }

    /**
     * Poora plugin darj karo (asal directory plugin ka roop).
     * Load [loadAll] par hoga.
     */
    @Synchronized
    fun register(plugin: HermesPlugin) {
        registerManifest(plugin.manifest)
        val key = plugin.manifest.registryKey
        val entry = entries[key]
        if (entry != null) {
            entries[key] = entry.copy(plugin = plugin)
        }
    }

    /**
     * Saare enabled plugins ko load karo — swatantra plugins ke
     * `register(ctx)` chalte hain; declarative bundled hisse
     * "loaded" nishan paate hain (unke tools HermesApp pehle se
     * darj kar chuka hota hai — yaha sirf ledger sach bolta hai).
     * Ek plugin ki galti baakiyo ko nahi rokti (asal loader bhi
     * per-plugin galti nigal kar aage badhta hai).
     */
    @Synchronized
    fun loadAll(toolRegistry: ToolRegistry, memoryProviders: MemoryProviderRegistry? = null) {
        for ((key, entry) in entries.toMap()) {
            if (!entry.enabled || entry.loaded) continue
            val plugin = entry.plugin
            if (plugin == null) {
                entries[key] = entry.copy(loaded = true)
                continue
            }
            try {
                // Har plugin ka apna ctx (asal PluginContext
                // per-plugin banta hai — pluginName locale
                // packs ke source attribution ke liye hai).
                val ctx = PluginContext(toolRegistry, memoryProviders, entry.manifest.name)
                plugin.register(ctx)
                entries[key] = entry.copy(loaded = true, error = null)
            } catch (e: Exception) {
                entries[key] = entry.copy(
                    loaded = false,
                    error = e.message ?: e::class.simpleName
                )
            }
        }
    }

    /** Saari entries, darj kram me. */
    @Synchronized
    fun all(): List<Entry> = entries.values.toList()

    /** Key ya naam se entry dhundho (case-insensitive). */
    @Synchronized
    fun find(keyOrName: String?): Entry? {
        val wanted = keyOrName?.trim()?.lowercase() ?: return null
        if (wanted.isEmpty()) return null
        for ((key, entry) in entries) {
            if (key.lowercase() == wanted ||
                entry.manifest.name.lowercase() == wanted
            ) {
                return entry
            }
        }
        return null
    }

    /** Kaunsa plugin is tool ko deta hai — provides_tools index. */
    @Synchronized
    fun providerOfTool(toolName: String): Entry? {
        val wanted = toolName.trim()
        return entries.values.firstOrNull { wanted in it.manifest.providesTools }
    }

    /** Kaunsa plugin is provider profile ko deta hai. */
    @Synchronized
    fun providerOfProfile(profileId: String): Entry? {
        val wanted = profileId.trim().lowercase()
        return entries.values.firstOrNull { entry ->
            wanted in entry.manifest.providesProviders.map { it.lowercase() }
        }
    }

    /** Kaunsa plugin is memory provider ko deta hai (§3). */
    @Synchronized
    fun providerOfMemoryProvider(providerName: String): Entry? {
        val wanted = providerName.trim().lowercase()
        return entries.values.firstOrNull { entry ->
            wanted in entry.manifest.providesMemoryProviders.map { it.lowercase() }
        }
    }

    /** Kaunsa plugin is bhasha ka language pack deta hai (§4 i18n). */
    @Synchronized
    fun providerOfLocale(lang: String): Entry? {
        val wanted = lang.trim().lowercase()
        return entries.values.firstOrNull { entry ->
            wanted in entry.manifest.providesLocales.map { it.lowercase() }
        }
    }
}

/**
 * Bundled plugin manifests — app ke andar bane hue plugin-roop
 * hisse. Fields asal `plugin.yaml` files se liye gaye hain jaha
 * woh maujood the (model-providers + web/ddgs + disk-cleanup); `image_gen` ka
 * manifest native backend ke hisaab se hai (asal category ka naam
 * aur kaam wahi, backend ek — chuna hua provider).
 */
fun bundledPluginManifests(): List<PluginManifest> = listOf(
    PluginManifest(
        name = "custom-provider",
        version = "1.0.0",
        description = "Custom / Ollama / local OpenAI-compatible endpoint",
        author = "Nous Research",
        providesProviders = listOf("custom"),
        kind = "model-provider",
        key = "model-providers/custom"
    ),
    PluginManifest(
        name = "freellmapi-provider",
        version = "1.0.0",
        description = "FreeLLM API Unified Flagship SOTA AI Gateway (158 Models)",
        author = "Radhe Solanki (Boss)",
        providesProviders = listOf("freellmapi"),
        kind = "model-provider",
        key = "model-providers/freellmapi"
    ),
    PluginManifest(
        name = "openrouter-provider",
        version = "1.0.0",
        description = "OpenRouter aggregator",
        author = "Nous Research",
        providesProviders = listOf("openrouter"),
        kind = "model-provider",
        key = "model-providers/openrouter"
    ),
    PluginManifest(
        name = "builtin-memory",
        version = "1.0.0",
        description = "Built-in file-backed memory provider (MEMORY.md / USER.md) — " +
            "§3 MemoryProvider contract ka default roop; bahari providers " +
            "(holographic/byterover/retaindb) §3 ke alag hisse hain",
        author = "NousResearch",
        providesMemoryProviders = listOf("builtin"),
        kind = "memory-provider",
        key = "memory/builtin"
    ),
    PluginManifest(
        name = "image_gen",
        version = "1.0.0",
        description = "Image generation backend — chune hue provider ke " +
            "images endpoint se tasveer banata hai (native Kotlin roop; " +
            "asal category ke 8 providers PARITY_LIST §12 me alag 🔨 hain)",
        author = "NousResearch",
        providesTools = listOf("image_generate"),
        kind = "backend",
        key = "image_gen"
    ),
    PluginManifest(
        name = "web-ddgs",
        version = "1.0.0",
        description = "DuckDuckGo web search — no API key required " +
            "(native Kotlin roop; ddgs Python package ki jagah seedha " +
            "HTTP endpoint)",
        author = "NousResearch",
        providesTools = listOf("web_search", "web_extract"),
        kind = "backend",
        key = "web/ddgs"
    ),
    PluginManifest(
        name = "disk-cleanup",
        version = "2.0.0",
        description = "Ephemeral files ki safai (native Kotlin roop: " +
            "`disk_cleanup` tool — storage status + sirf app ke " +
            "cache/temp folders ki safai; user files ko haath nahi. " +
            "Hook-based auto-track wala hissa §1 hooks ke saath baaki)",
        author = "@LVT382009 (original), NousResearch (plugin port)",
        providesTools = listOf("disk_cleanup"),
        providesHooks = listOf("pre_tool_call", "post_tool_call", "on_session_end"),
        kind = "standalone",
        key = "disk-cleanup"
    ),
    PluginManifest(
        name = "security-guidance",
        version = "0.1.0",
        description = "File-write tools (write_file / patch / skill_manage) par security warnings — 25 known-dangerous patterns (pickle, eval, shell injection, XSS, TLS off, ECB, unsafe YAML/torch load...) scan karke tool result par ⚠️ Security guidance block lagata hai; file phir bhi likhi jati hai (warn default; SECURITY_GUIDANCE_BLOCK=1 par refuse, SECURITY_GUIDANCE_DISABLE=1 kill switch)",
        author = "Anthropic (patterns, Apache-2.0) / NousResearch (Hermes plugin port)",
        providesHooks = listOf("pre_tool_call", "transform_tool_result"),
        kind = "standalone",
        key = "security-guidance"
    )
)
