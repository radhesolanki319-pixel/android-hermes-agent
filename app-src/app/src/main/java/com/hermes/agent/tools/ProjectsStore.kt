package com.hermes.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.SecureRandom

/**
 * First-class Projects ka store — PARITY_LIST §11.
 *
 * Asal roop: `hermes_cli/projects_db.py` — per-profile
 * `projects.db` (SQLite) me named workspaces: har project ka
 * id/slug/name, folders (ek primary), aur profile-global
 * active pointer (`project_meta` ki `active_id`).
 *
 * Android roop: wahi semantics, storage app ke apne data me
 * ek JSON file (`projects.json`) — phone par SQLite ki jagah
 * yahi file store hai, vyavhaar (slug niyam, primary-path
 * dedup, path-ownership) asal jaisa rakha gaya hai.
 */

/** Ek project ka folder (asal ProjectFolder). */
data class ProjectFolder(
    val path: String,
    val label: String? = null,
    val isPrimary: Boolean = false,
    val addedAt: Long = 0
)

/** Ek first-class Project (asal Project dataclass ka tool-hissa). */
data class Project(
    val id: String,
    val slug: String,
    val name: String,
    val createdAt: Long,
    val description: String? = null,
    val icon: String? = null,
    val color: String? = null,
    val boardSlug: String? = null,
    val primaryPath: String? = null,
    val archived: Boolean = false,
    val folders: List<ProjectFolder> = emptyList()
)

/** Slug ke niyam (asal _slugify / normalize_slug). */
object ProjectSlugs {
    private val SLUG_RE = Regex("^[a-z0-9][a-z0-9\\-_]{0,63}$")
    private val NON_SLUG_RUN = Regex("[^a-z0-9]+")

    /** Naam se slug candidate banao (best-effort, asal _slugify). */
    fun slugify(name: String): String {
        val s = NON_SLUG_RUN.replace((name).trim().lowercase(), "-").trim('-', '_')
        return s.take(64).trim('-', '_').ifEmpty { "project" }
    }

    /**
     * Slug ko lowercase + strip karke jaancho; khaali ho toh null.
     * Galat slug par IllegalArgumentException (asal ValueError)
     * usi sandesh ke saath.
     */
    fun normalizeSlug(slug: String?): String? {
        val s = slug?.trim()?.lowercase().orEmpty()
        if (s.isEmpty()) return null
        if (!SLUG_RE.matches(s)) {
            throw IllegalArgumentException(
                "invalid project slug '$slug': must be 1-64 chars, lowercase " +
                    "alphanumerics / hyphens / underscores, not starting with " +
                    "'-' or '_'"
            )
        }
        return s
    }
}

/**
 * Path saaf karna (asal _normalize_path): ~ kholo, absolute
 * banao, trailing separator hatao. `homeDir` aur `cwd` seams
 * hain taaki test me asal filesystem na chhuna pade.
 */
class ProjectPaths(
    private val homeDir: String = System.getProperty("user.home") ?: "/",
    private val cwd: String = System.getProperty("user.dir") ?: "/"
) {
    fun normalizePath(path: String): String {
        var p = path.trim()
        if (p == "~") p = homeDir
        else if (p.startsWith("~/") || p.startsWith("~\\")) p = homeDir + p.substring(1)
        if (!p.startsWith("/")) p = "$cwd/$p"
        val parts = mutableListOf<String>()
        for (segment in p.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(segment)
            }
        }
        return "/" + parts.joinToString("/")
    }

    /** Primary-path dedup ki tulna key (asal _primary_path_key). */
    fun primaryPathKey(path: String): String = normalizePath(path)
}

/** Projects store ka contract (asal projects_db ke tool-wale kaam). */
interface ProjectsStore {
    fun listProjects(includeArchived: Boolean = false): List<Project>
    fun getProject(idOrSlug: String): Project?
    fun findByPrimaryPath(path: String, includeArchived: Boolean = false): Project?
    fun createProject(
        name: String,
        slug: String? = null,
        folders: List<String> = emptyList(),
        primaryPath: String? = null
    ): String

    fun setActive(projectId: String?)
    fun getActiveId(): String?
    fun projectForPath(path: String, includeArchived: Boolean = false): Project?
}

/** Project ka primary path (asal _primary_path helper). */
fun projectPrimaryPath(project: Project): String? {
    if (!project.primaryPath.isNullOrEmpty()) return project.primaryPath
    for (folder in project.folders) {
        if (folder.isPrimary) return folder.path
    }
    return project.folders.firstOrNull()?.path
}

/**
 * JSON-file wala `ProjectsStore` — data ek file me rehta hai:
 * {"projects": [...], "meta": {"active_id": ...}}. Har badlav
 * atomic (temp file + rename) likha jata hai.
 */
class FileProjectsStore(
    private val file: File,
    private val paths: ProjectPaths = ProjectPaths(),
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val idGenerator: () -> String = { defaultProjectId() }
) : ProjectsStore {

    private val lock = Any()
    private var loaded = false
    private val projects = mutableListOf<Project>()
    private var activeId: String? = null

    override fun listProjects(includeArchived: Boolean): List<Project> = synchronized(lock) {
        ensureLoaded()
        projects
            .filter { includeArchived || !it.archived }
            .sortedBy { it.createdAt }
    }

    override fun getProject(idOrSlug: String): Project? = synchronized(lock) {
        ensureLoaded()
        projects.firstOrNull { it.id == idOrSlug }
            ?: projects.firstOrNull { it.slug == idOrSlug.lowercase() }
    }

    override fun findByPrimaryPath(path: String, includeArchived: Boolean): Project? {
        val key = paths.primaryPathKey(path)
        if (key.isEmpty()) return null
        return listProjects(includeArchived).firstOrNull { project ->
            val primary = projectPrimaryPath(project)
            primary != null && paths.primaryPathKey(primary) == key
        }
    }

    override fun createProject(
        name: String,
        slug: String?,
        folders: List<String>,
        primaryPath: String?
    ): String = synchronized(lock) {
        ensureLoaded()
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            throw IllegalArgumentException("project name must not be empty")
        }
        val slugCandidate = if (!slug.isNullOrBlank()) {
            ProjectSlugs.normalizeSlug(slug)!!
        } else {
            ProjectSlugs.slugify(cleanName)
        }
        val now = nowSeconds()
        val folderPaths = LinkedHashSet<String>()
        for (folder in folders) {
            val normalized = paths.normalizePath(folder)
            if (normalized.isNotEmpty()) folderPaths.add(normalized)
        }
        var primary = primaryPath?.let { paths.normalizePath(it) }?.takeIf { it.isNotEmpty() }
        if (primary != null && primary !in folderPaths) {
            // Primary ko folder set ke aage jodo (asal create_project).
            val reordered = LinkedHashSet<String>()
            reordered.add(primary)
            reordered.addAll(folderPaths)
            folderPaths.clear()
            folderPaths.addAll(reordered)
        }
        if (primary == null && folderPaths.isNotEmpty()) {
            primary = folderPaths.first()
        }
        if (primary != null) {
            val existing = findByPrimaryPath(primary)
            if (existing != null) {
                throw IllegalArgumentException(
                    "folder already belongs to project '${existing.slug}' (${existing.id}); " +
                        "switch to it instead of creating a duplicate"
                )
            }
        }
        val pid = idGenerator()
        val project = Project(
            id = pid,
            slug = uniqueSlug(slugCandidate),
            name = cleanName,
            createdAt = now,
            primaryPath = primary,
            folders = folderPaths.map { path ->
                ProjectFolder(path = path, isPrimary = path == primary, addedAt = now)
            }
        )
        projects.add(project)
        saveLocked()
        pid
    }

    override fun setActive(projectId: String?) = synchronized(lock) {
        ensureLoaded()
        activeId = projectId
        saveLocked()
    }

    override fun getActiveId(): String? = synchronized(lock) {
        ensureLoaded()
        activeId
    }

    override fun projectForPath(path: String, includeArchived: Boolean): Project? {
        if (path.isBlank()) return null
        val target = paths.normalizePath(path)
        var best: Project? = null
        var bestLength = -1
        for (project in listProjects(includeArchived)) {
            for (folder in project.folders) {
                val stem = folder.path.trimEnd('/', '\\')
                val owns = target == folder.path ||
                    target.startsWith("$stem/") ||
                    target.startsWith("$stem\\")
                if (owns && folder.path.length > bestLength) {
                    best = project
                    bestLength = folder.path.length
                }
            }
        }
        return best
    }

    /** Candidate slug ko unique banao (asal _unique_slug: -2, -3, ...). */
    private fun uniqueSlug(candidate: String): String {
        var n = 1
        var slug = candidate
        while (projects.any { it.slug == slug }) {
            n += 1
            val suffix = "-$n"
            slug = candidate.take(64 - suffix.length).trimEnd('-', '_') + suffix
        }
        return slug
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val text = try {
            if (file.isFile) file.readText() else null
        } catch (e: Exception) {
            null
        } ?: return
        val root = try {
            Json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            return
        }
        val rows = (root["projects"] as? JsonArray) ?: return
        for (row in rows) {
            val obj = row as? JsonObject ?: continue
            projects.add(projectFromJson(obj))
        }
        val meta = root["meta"] as? JsonObject
        activeId = (meta?.get("active_id") as? JsonPrimitive)?.contentOrNull
    }

    private fun saveLocked() {
        val root = buildJsonObject {
            put("projects", buildJsonArray { for (project in projects) add(projectToJson(project)) })
            put("meta", buildJsonObject {
                if (activeId != null) put("active_id", activeId) else put("active_id", JsonNull)
            })
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(Json.encodeToString(JsonElement.serializer(), root))
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun projectToJson(project: Project): JsonObject = buildJsonObject {
        put("id", project.id)
        put("slug", project.slug)
        put("name", project.name)
        put("created_at", project.createdAt)
        put("archived", project.archived)
        if (project.description != null) put("description", project.description)
        if (project.icon != null) put("icon", project.icon)
        if (project.color != null) put("color", project.color)
        if (project.boardSlug != null) put("board_slug", project.boardSlug)
        if (project.primaryPath != null) put("primary_path", project.primaryPath)
        put("folders", buildJsonArray {
            for (folder in project.folders) {
                add(buildJsonObject {
                    put("path", folder.path)
                    if (folder.label != null) put("label", folder.label)
                    put("is_primary", folder.isPrimary)
                    put("added_at", folder.addedAt)
                })
            }
        })
    }

    private fun projectFromJson(obj: JsonObject): Project {
        fun text(key: String): String? =
            (obj[key] as? JsonPrimitive)?.contentOrNull
        val folders = ((obj["folders"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { element ->
            val folder = element as? JsonObject ?: return@mapNotNull null
            val path = (folder["path"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            ProjectFolder(
                path = path,
                label = (folder["label"] as? JsonPrimitive)?.contentOrNull,
                isPrimary = (folder["is_primary"] as? JsonPrimitive)?.contentOrNull == "true",
                addedAt = (folder["added_at"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0
            )
        }
        return Project(
            id = text("id") ?: "",
            slug = text("slug") ?: "",
            name = text("name") ?: "",
            createdAt = text("created_at")?.toLongOrNull() ?: 0,
            description = text("description"),
            icon = text("icon"),
            color = text("color"),
            boardSlug = text("board_slug"),
            primaryPath = text("primary_path"),
            archived = text("archived") == "true",
            folders = folders
        )
    }

    companion object {
        /** Asal id roop: "p_" + 8 hex akshar (secrets.token_hex(4)). */
        fun defaultProjectId(): String {
            val bytes = ByteArray(4)
            SecureRandom().nextBytes(bytes)
            return "p_" + bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
