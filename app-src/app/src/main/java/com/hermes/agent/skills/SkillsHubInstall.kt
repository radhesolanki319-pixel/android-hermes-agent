package com.hermes.agent.skills

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Skills Hub ka install/uninstall/update hissa — asal
 * `tools/skills_hub_install.py` ka Kotlin roop।
 *
 * Akhand pravah: bundle → quarantine (har path jaanch) →
 * SkillsGuard scan (cached, guard ke asal signatures se) →
 * policy nirnay → install_from_quarantine (move + lock entry +
 * audit log + usage ledger)।
 */

/** Bundle ki files ko quarantine me rakho, har path pehle jaanch kar (asal `quarantine_bundle`)। */
fun hubQuarantineBundle(paths: HubPaths, bundle: SkillBundle): File {
    paths.quarantineDir.mkdirs()
    // Validate FIRST — ek kharab path poori bundle ko reject karta
    // hai, aadhi-quarantine state kabhi nahi chhodte।
    for (relPath in bundle.files.keys) {
        hubValidateBundleRelPath(relPath)
    }
    if ("SKILL.md" !in bundle.files) {
        throw IllegalArgumentException("Bundle is missing SKILL.md")
    }
    val dest = File(paths.quarantineDir, bundle.name)
    if (dest.exists()) dest.deleteRecursively()
    dest.mkdirs()
    for ((relPath, content) in bundle.files) {
        val target = File(dest, relPath)
        target.parentFile?.mkdirs()
        target.writeBytes(content)
    }
    return dest
}

/** Ek category dir ke andar seedhe baithi skill dirs (asal `_category_skill_dirs`)। */
private fun hubCategorySkillDirs(categoryDir: File, skillName: String): Set<File> {
    val names = LinkedHashSet<File>()
    fun scanDir(current: File) {
        val entries = current.listFiles() ?: return
        for (child in entries) {
            if (!child.isDirectory) continue
            val parts = child.relativeTo(categoryDir).path
                .split(File.separatorChar).filter { it.isNotEmpty() }
            if (hubIsExcludedSkillPath(parts, skillMdAt = { rel ->
                    File(categoryDir, rel.joinToString(File.separator)).isFile
                })
            ) {
                continue
            }
            if (File(child, "SKILL.md").isFile) names.add(child)
        }
    }
    val entries = categoryDir.listFiles() ?: return emptySet()
    for (child in entries) {
        if (!child.isDirectory) continue
        if (File(child, "SKILL.md").isFile) {
            names.add(child)
        } else if (!hubIsExcludedSkillPath(listOf(child.name), skillMdAt = { false })) {
            scanDir(child)
        }
    }
    return names
}

/**
 * Install target surakshit hai ya nahi — (true, null) = ok,
 * (false, kaaran) = rok। Asal `_check_install_target`।
 */
fun hubCheckInstallTarget(skillsRoot: File, target: File, skillName: String): Pair<Boolean, String?> {
    val targetName = target.name
    if (targetName != skillName) {
        return false to "Install path must end with skill name '$skillName'."
    }
    if (target.exists() && !target.isDirectory) {
        return false to "Install target '$target' exists and is not a directory."
    }

    // Kisi maujooda skill ke andar nest karna mana hai — usse nested
    // skill baad me "installed" bankar dikhegi aur updates confuse
    // honge।
    var ancestor = target.parentFile
    while (ancestor != null && ancestor != skillsRoot && skillsRoot in ancestor.ancestors()) {
        if (File(ancestor, "SKILL.md").isFile && ancestor.name != skillName) {
            return false to
                "Install target '$target' is inside existing skill '${ancestor.name}'."
        }
        ancestor = ancestor.parentFile
    }

    // Category ko bucket (official/examples, plugins/...) nahi banna
    // chahiye — warna skill flat scan se gayab ho jati hai।
    val parent = target.parentFile
    if (parent != null && parent != skillsRoot) {
        val occupied = hubCategorySkillDirs(parent, skillName)
        if (parent.name !in setOf("optional", "hub") && occupied.isEmpty() &&
            !File(parent, "SKILL.md").isFile
        ) {
            return false to
                "Refusing to install into category '${parent.name}' because it has " +
                "no direct skill directories."
        }
    }
    return true to null
}

private fun File.ancestors(): List<File> {
    val out = ArrayList<File>()
    var cur = parentFile
    while (cur != null) {
        out.add(cur)
        cur = cur.parentFile
    }
    return out
}

/**
 * Bundle ka content hash — SkillsGuard.contentHash ke saath
 * symmetric rehna chahiye (sorted paths + NUL + bytes, sha256 ke
 * pehle 16 hex)।
 */
fun hubBundleContentHash(bundle: SkillBundle): String {
    val md = MessageDigest.getInstance("SHA-256")
    val items = bundle.files.entries.map { (rel, data) ->
        hubNormalizeBundlePath(rel, "bundle file path", allowNested = true) to data
    }.sortedBy { it.first }
    for ((rel, data) in items) {
        md.update(rel.toByteArray(Charsets.UTF_8))
        md.update(0)
        md.update(data)
    }
    val digest = md.digest().joinToString("") { "%02x".format(it) }
    return "sha256:${digest.substring(0, 16)}"
}

/**
 * Quarantined skill ko asal jagah par le jao (asal
 * `install_from_quarantine`): safety jaanch → symlink inkaar →
 * move → lock entry → audit log → usage ledger।
 *
 * Safal ho toh (skillName, installPath), warna (null, kaaran)।
 */
suspend fun hubInstallFromQuarantine(
    state: SkillsHubState,
    quarantinePath: File,
    bundle: SkillBundle,
    category: String = "",
    scanVerdict: String = "",
    scanProvenance: JsonObject = buildJsonObject { }
): Pair<String?, String?> {
    val paths = state.paths
    val skillsRoot = paths.skillsRoot
    val lock = HubLockFile(paths)
    val normalizedQuarantine = quarantinePath.canonicalFile
    if (paths.quarantineDir.canonicalFile !in normalizedQuarantine.ancestors() &&
        normalizedQuarantine != paths.quarantineDir.canonicalFile
    ) {
        return null to "Refusing to install from non-quarantine path: $quarantinePath"
    }
    if (!quarantinePath.isDirectory) {
        return null to "Quarantine path does not exist: $quarantinePath"
    }
    val skillName = bundle.name
    val cat = category.trim().trim('/')

    // Symlink inkaar: quarantine ke andar ka koi bhi entry (aur
    // quarantine dir khud) link nahi hona chahiye।
    if (java.nio.file.Files.isSymbolicLink(quarantinePath.toPath())) {
        return null to "Refusing to install skill with symlinked files: $skillName"
    }
    var symlinkFound: File? = null
    quarantinePath.walkTopDown().forEach { entry ->
        if (symlinkFound == null && java.nio.file.Files.isSymbolicLink(entry.toPath())) {
            symlinkFound = entry
        }
    }
    if (symlinkFound != null) {
        return null to "Refusing to install skill with symlinked files: $skillName"
    }

    val dest = if (cat.isNotEmpty()) {
        File(File(skillsRoot, cat), skillName)
    } else {
        File(skillsRoot, skillName)
    }
    val (ok, reason) = hubCheckInstallTarget(skillsRoot, dest, skillName)
    if (!ok) return null to reason

    if (dest.exists()) dest.deleteRecursively()
    dest.parentFile?.mkdirs()
    // Asal shutil.move — same filesystem par rename, warna copy+delete।
    if (!quarantinePath.renameTo(dest)) {
        quarantinePath.copyRecursively(dest, overwrite = true)
        quarantinePath.deleteRecursively()
    }

    val installPath = dest.relativeTo(skillsRoot).path.replace(File.separatorChar, '/')
    val hash = hubBundleContentHash(bundle)
    val fileList = bundle.files.keys.map {
        hubNormalizeBundlePath(it, "bundle file path", allowNested = true)
    }.sorted()
    try {
        lock.recordInstall(
            name = skillName, source = bundle.source, identifier = bundle.identifier,
            trustLevel = bundle.trustLevel, scanVerdict = scanVerdict,
            skillHash = hash, installPath = installPath, files = fileList,
            metadata = bundle.metadata, scanProvenance = scanProvenance
        )
    } catch (e: IllegalArgumentException) {
        return null to (e.message ?: "Invalid install path")
    }
    state.appendAuditLog(
        "INSTALL", skillName, bundle.source, bundle.trustLevel,
        scanVerdict.ifEmpty { "installed" }, "hash=$hash"
    )
    try {
        SkillUsageStore(skillsRoot).recordInstalled(skillName)
    } catch (e: Exception) {
        // Usage tracking kabhi install ko fail nahi karta (asal bhi
        // hook ko best-effort rakhta hai)।
    }
    return skillName to null
}

/** Lock path ko surakshit tareeke se resolved install path do (asal `_resolve_lock_install_path`)। */
private fun hubResolveLockInstallPath(skillsRoot: File, name: String, entry: JsonObject): File? {
    val installPath = try {
        hubNormalizeLockInstallPath(entry.str("install_path"), name)
    } catch (e: IllegalArgumentException) {
        return null
    }
    // Har component par symlink jaanch: resolved path root ke andar
    // hi rehna chahiye aur koi hissa link nahi hona chahiye।
    var current = skillsRoot
    for (part in installPath.split('/')) {
        current = File(current, part)
        if (java.nio.file.Files.isSymbolicLink(current.toPath())) return null
    }
    val resolved = File(skillsRoot, installPath).canonicalFile
    val rootCanonical = skillsRoot.canonicalFile
    if (resolved != rootCanonical && rootCanonical !in resolved.ancestors()) return null
    return resolved
}

/** Hub se lagi skill hatao (asal `uninstall_skill`)। Safal ho toh null, warna kaaran। */
fun hubUninstallSkill(state: SkillsHubState, name: String): String? {
    val paths = state.paths
    val lock = HubLockFile(paths)
    val entry = lock.getInstalled(name)
        ?: return "Skill '$name' was not installed via the hub."
    val installPath = hubResolveLockInstallPath(paths.skillsRoot, name, entry)
        ?: return "Refusing to uninstall '$name': invalid install path in lock file."
    if (installPath.exists()) {
        if (java.nio.file.Files.isSymbolicLink(installPath.toPath())) {
            installPath.delete()
        } else {
            installPath.deleteRecursively()
        }
    }
    lock.recordUninstall(name)
    state.appendAuditLog(
        "UNINSTALL", name, entry.str("source"), entry.str("trust_level"), "removed"
    )
    return null
}

/** Install ho chuki skills ke updates dekho (asal `check_for_skill_updates`)। */
suspend fun hubCheckForSkillUpdates(
    paths: HubPaths,
    sources: List<SkillSource>
): List<JsonObject> {
    val lock = HubLockFile(paths)
    val data = lock.load()
    val installed = data["installed"] as? JsonObject ?: return emptyList()
    val updates = ArrayList<JsonObject>()
    for ((name, entryEl) in installed) {
        val entry = entryEl as? JsonObject ?: continue
        val sourceId = entry.str("source")
        val identifier = entry.str("identifier")
        val row = buildJsonObject {
            put("name", name)
            put("source", sourceId)
            put("identifier", identifier)
        }
        val adapter = sources.firstOrNull { it.sourceId == sourceId }
        if (adapter == null || identifier.isEmpty()) {
            updates.add(JsonObject(row + ("status" to kotlinx.serialization.json.JsonPrimitive("unavailable"))))
            continue
        }
        // Sirf asal source se hi fetch — kabhi doosre source par
        // fallback nahi (provenance pinning)।
        val installPath = hubResolveLockInstallPath(paths.skillsRoot, name, entry)
        if (installPath == null || !installPath.exists()) {
            updates.add(JsonObject(row + ("status" to kotlinx.serialization.json.JsonPrimitive("orphaned"))))
            continue
        }
        val current = (entry["metadata"] as? JsonObject)?.str("source_revision") ?: ""
        val latest = try {
            adapter.currentRevision(identifier)
        } catch (e: Exception) {
            ""
        }
        if (current.isNotEmpty() && latest.isNotEmpty()) {
            val status = if (current == latest) "up_to_date" else "update_available"
            updates.add(
                JsonObject(
                    row + mapOf(
                        "status" to kotlinx.serialization.json.JsonPrimitive(status),
                        "current_revision" to kotlinx.serialization.json.JsonPrimitive(current),
                        "latest_revision" to kotlinx.serialization.json.JsonPrimitive(latest)
                    )
                )
            )
            continue
        }
        val bundle = try {
            adapter.fetch(identifier)
        } catch (e: Exception) {
            null
        }
        if (bundle == null) {
            updates.add(JsonObject(row + ("status" to kotlinx.serialization.json.JsonPrimitive("unavailable"))))
            continue
        }
        val newHash = hubBundleContentHash(bundle)
        val oldHash = entry.str("content_hash")
        if (oldHash.isEmpty()) {
            updates.add(JsonObject(row + ("status" to kotlinx.serialization.json.JsonPrimitive("invalid_install"))))
        } else if (newHash == oldHash) {
            updates.add(JsonObject(row + ("status" to kotlinx.serialization.json.JsonPrimitive("up_to_date"))))
        } else {
            updates.add(JsonObject(row + ("status" to kotlinx.serialization.json.JsonPrimitive("update_available"))))
        }
    }
    return updates
}
