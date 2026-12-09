package com.hermes.agent.skills

import com.hermes.agent.providers.ProviderKeyStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Skills Hub ka mukhya pravesh bindu — asal `tools/skills_hub.py`
 * (library) + `hermes_cli/skills_hub.py` (do_search / do_install /
 * do_inspect / do_update / do_uninstall) ka Kotlin roop।
 *
 * **Yeh agent tool NAHI hai** — asal hub bhi library hai (CLI aur
 * dashboard use karte hain); isliye yahan koi ToolHandler nahi
 * hai, sirf saaf callable methods hain। UI/CLI wiring alag se
 * hogi (report me pending wiring dekho)।
 *
 * GitHub token kabhi hardcode nahi hota: [ProviderKeyStore] se
 * `github_token` / `gh_token` keys padhi jati hain (user ne
 * Settings me jo save kiya ho)।
 */

sealed interface HubInstallResult {
    data class Installed(val name: String, val installPath: String) : HubInstallResult
    data class Blocked(val reason: String, val verdict: String, val findings: String) : HubInstallResult
    data class NeedsConfirmation(val verdict: String, val findings: String) : HubInstallResult
    data class NeedsName(val bundleIdentifier: String) : HubInstallResult
    data class AlreadyInstalled(val name: String) : HubInstallResult
    data class NotFound(val identifier: String) : HubInstallResult
    data class Ambiguous(val candidates: List<SkillMeta>) : HubInstallResult
    data class Failed(val reason: String) : HubInstallResult
}

data class HubInstalledSkill(
    val name: String,
    val source: String,
    val identifier: String,
    val trustLevel: String,
    val installPath: String,
    val installedAt: String
)

data class HubInspectResult(val meta: SkillMeta, val preview: String)

class SkillsHub(
    val skillsRoot: File,
    private val keyStore: ProviderKeyStore? = null,
    private val optionalSkillsDir: File? = null
) {
    val state: SkillsHubState = SkillsHubState(HubPaths(skillsRoot))

    val auth: GitHubAuth = GitHubAuth {
        keyStore?.getApiKey("github_token") ?: keyStore?.getApiKey("gh_token")
    }

    /** Router har baar taaza banta hai taaki taps.json ke badlav turant dikhein। */
    fun sources(): List<SkillSource> = hubCreateSourceRouter(state, auth, optionalSkillsDir)

    // ---------------------------------------------------------------
    // Khoj / browse / inspect
    // ---------------------------------------------------------------

    suspend fun search(
        query: String, limit: Int = 10, sourceFilter: String = "all"
    ): List<SkillMeta> = hubUnifiedSearch(query, sources(), sourceFilter, limit)

    suspend fun browse(
        page: Int = 1, pageSize: Int = 20, sourceFilter: String = "all"
    ): HubBrowsePage = hubBrowseSkills(sources(), page, pageSize, sourceFilter)

    /** Meta + SKILL.md ki pehli 50 lines ka preview (asal `do_inspect`)। */
    suspend fun inspect(identifier: String, sourceId: String? = null): HubInspectResult? =
        withContext(Dispatchers.IO) {
            val adapters = filteredAdapters(sourceId)
            var meta: SkillMeta? = null
            var usedAdapter: SkillSource? = null
            for (adapter in adapters) {
                val m = try {
                    adapter.inspect(identifier)
                } catch (e: Exception) {
                    null
                }
                if (m != null) {
                    meta = m
                    usedAdapter = adapter
                    break
                }
            }
            val foundMeta = meta ?: return@withContext null
            var preview = ""
            if (usedAdapter != null) {
                val bundle = try {
                    usedAdapter.fetch(identifier)
                } catch (e: Exception) {
                    null
                }
                val skillMd = bundle?.textFile("SKILL.md")
                if (skillMd != null) {
                    preview = skillMd.lines().take(50).joinToString("\n")
                }
            }
            HubInspectResult(foundMeta, preview)
        }

    // ---------------------------------------------------------------
    // Install — asal `_install_skill` ka poora pravah
    // ---------------------------------------------------------------

    suspend fun install(
        identifier: String,
        category: String = "",
        force: Boolean = false,
        nameOverride: String = "",
        sourceId: String? = null,
        confirmed: Boolean = false
    ): HubInstallResult = withContext(Dispatchers.IO) {
        state.ensureHubDirs()
        var resolvedId = identifier.trim()
        var resolvedSource = sourceId

        // Chhota naam? Pehle khoj se pakka identifier banao
        // (asal `_resolve_short_name`)।
        if ('/' !in resolvedId && !resolvedId.startsWith("http")) {
            when (val resolution = resolveShortName(resolvedId)) {
                is ShortNameResolution.Found -> {
                    resolvedId = resolution.meta.identifier
                    resolvedSource = resolution.meta.source
                }
                is ShortNameResolution.Ambiguous ->
                    return@withContext HubInstallResult.Ambiguous(resolution.candidates)
                ShortNameResolution.NotFound ->
                    return@withContext HubInstallResult.NotFound(identifier)
            }
        }

        // Ek adapter se (meta, bundle) lao — pehla safal jeet-ta hai।
        var bundle: SkillBundle? = null
        for (adapter in filteredAdapters(resolvedSource)) {
            val fetched = try {
                adapter.fetch(resolvedId)
            } catch (e: Exception) {
                null
            }
            if (fetched != null) {
                bundle = fetched
                break
            }
        }
        val resolvedBundle = bundle ?: return@withContext HubInstallResult.NotFound(resolvedId)

        // URL bundle: naam pakka hona chahiye (asal interactive
        // prompt; yahan caller ko NeedsName milta hai)।
        if (nameOverride.isNotEmpty()) {
            try {
                hubValidateSkillName(nameOverride)
            } catch (e: IllegalArgumentException) {
                return@withContext HubInstallResult.Failed("Invalid --name value: ${e.message}")
            }
            resolvedBundle.name = nameOverride
        } else if (resolvedBundle.source == "url") {
            return@withContext HubInstallResult.NeedsName(resolvedBundle.identifier)
        }

        // Official category identifier ke tukdo se (asal pravah)।
        var effectiveCategory = category
        if (effectiveCategory.isEmpty() && resolvedBundle.source == "official") {
            val parts = resolvedBundle.identifier.split('/').filter { it.isNotEmpty() }
            if (parts.size > 2) effectiveCategory = parts[1]
        }

        // Pehle se lagi hai? Lock dekho।
        val lock = HubLockFile(state.paths)
        val existing = lock.getInstalled(resolvedBundle.name)
        if (existing != null && !force) {
            return@withContext HubInstallResult.AlreadyInstalled(resolvedBundle.name)
        }

        // Quarantine → guard scan → policy nirnay।
        val quarantine = try {
            hubQuarantineBundle(state.paths, resolvedBundle)
        } catch (e: IllegalArgumentException) {
            return@withContext HubInstallResult.Failed(e.message ?: "Invalid bundle")
        }
        val scanSource = if (resolvedBundle.source == "official") {
            "official"
        } else {
            resolvedBundle.identifier
        }
        val (scanResult, scanProvenance) = SkillsGuard.scanSkillCached(
            quarantine, scanSource, "", state.paths.scanCacheDir
        )
        val findingsSummary = scanResult.findings.take(10).joinToString("\n") {
            "[${it.severity}] ${it.patternId}: ${it.description}"
        }
        when (val allowed = SkillsGuard.shouldAllowInstall(scanResult, force).allowed) {
            false -> {
                quarantine.deleteRecursively()
                return@withContext HubInstallResult.Blocked(
                    reason = "Blocked by security policy (${scanResult.verdict})",
                    verdict = scanResult.verdict, findings = findingsSummary
                )
            }
            null -> {
                if (!confirmed) {
                    // Asal CLI yahan prompt karta hai; library roop
                    // me caller ko nirnay wapas milta hai।
                    // Quarantine saaf — dobara call par taaza
                    // download hoga (report me note hai)।
                    quarantine.deleteRecursively()
                    return@withContext HubInstallResult.NeedsConfirmation(
                        verdict = scanResult.verdict, findings = findingsSummary
                    )
                }
            }
            true -> Unit
        }

        val (installedName, error) = hubInstallFromQuarantine(
            state, quarantine, resolvedBundle, effectiveCategory,
            scanVerdict = scanResult.verdict, scanProvenance = scanProvenance
        )
        if (installedName == null) {
            quarantine.deleteRecursively()
            return@withContext HubInstallResult.Failed(error ?: "Install failed")
        }
        val entry = HubLockFile(state.paths).getInstalled(installedName)
        HubInstallResult.Installed(installedName, entry?.str("install_path") ?: installedName)
    }

    // ---------------------------------------------------------------
    // Uninstall / list / update
    // ---------------------------------------------------------------

    /** Safal ho toh null, warna kaaran (asal `do_uninstall`)। */
    fun uninstall(name: String): String? {
        state.ensureHubDirs()
        return hubUninstallSkill(state, name)
    }

    /** Lock file se hub-installed skills ki soochi (asal `do_list`)। */
    fun listInstalled(): List<HubInstalledSkill> {
        return HubLockFile(state.paths).listInstalled().map { entry ->
            HubInstalledSkill(
                name = entry.str("name"),
                source = entry.str("source"),
                identifier = entry.str("identifier"),
                trustLevel = entry.str("trust_level"),
                installPath = entry.str("install_path"),
                installedAt = entry.str("installed_at")
            )
        }.sortedBy { it.name }
    }

    suspend fun checkUpdates(): List<JsonObject> =
        hubCheckForSkillUpdates(state.paths, sources())

    /** Ek skill ka update: check → asal source se pinned reinstall (asal `do_update`)। */
    suspend fun update(name: String): HubInstallResult {
        val updates = checkUpdates()
        val row = updates.firstOrNull { it.str("name") == name }
            ?: return HubInstallResult.NotFound(name)
        return when (row.str("status")) {
            "up_to_date" -> HubInstallResult.AlreadyInstalled(name)
            "update_available" -> {
                val entry = HubLockFile(state.paths).getInstalled(name)
                val installPath = entry?.str("install_path") ?: name
                val segments = installPath.split('/').filter { it.isNotEmpty() }
                val category = if (segments.size > 1) {
                    segments.dropLast(1).joinToString("/")
                } else {
                    ""
                }
                install(
                    identifier = row.str("identifier"), category = category,
                    force = true, sourceId = row.str("source").ifEmpty { null },
                    confirmed = true
                )
            }
            else -> HubInstallResult.Failed("Cannot update '$name': ${row.str("status")}")
        }
    }

    // ---------------------------------------------------------------
    // Taps
    // ---------------------------------------------------------------

    fun listTaps(): List<JsonObject> = TapsManager(state.paths).listTaps()

    fun addTap(repo: String, path: String = "skills/"): Boolean =
        TapsManager(state.paths).add(repo, path)

    fun removeTap(repo: String): Boolean = TapsManager(state.paths).remove(repo)

    // ---------------------------------------------------------------
    // Sahayak
    // ---------------------------------------------------------------

    private fun filteredAdapters(sourceId: String?): List<SkillSource> {
        val all = sources()
        if (sourceId.isNullOrEmpty()) return all
        return all.filter { it.sourceId == sourceId }
    }

    private sealed interface ShortNameResolution {
        data class Found(val meta: SkillMeta) : ShortNameResolution
        data class Ambiguous(val candidates: List<SkillMeta>) : ShortNameResolution
        data object NotFound : ShortNameResolution
    }

    /** Asal `_resolve_short_name` + `_exact_name_hits`: exact naam
     *  wale hits; ek se zyada hon toh official jeet-ta hai। */
    private suspend fun resolveShortName(query: String): ShortNameResolution {
        val results = hubUnifiedSearch(query, sources(), limit = 20)
        val key = hubSlugKey(query)
        val hits = results.filter { meta ->
            hubSlugKey(meta.name) == key ||
                hubSlugKey(meta.identifier.trimEnd('/').substringAfterLast('/')) == key
        }
        if (hits.isEmpty()) return ShortNameResolution.NotFound
        if (hits.size == 1) return ShortNameResolution.Found(hits[0])
        val official = hits.filter { it.source == "official" }
        if (official.size == 1) return ShortNameResolution.Found(official[0])
        return ShortNameResolution.Ambiguous(hits)
    }
}

/** Naam/identifier ka slug-key: sirf a-z0-9, lowercase (asal `_slug_key`)। */
internal fun hubSlugKey(value: String): String =
    value.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
