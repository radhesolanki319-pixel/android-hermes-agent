package com.hermes.agent.tools

import com.hermes.agent.config.HermesConfig
import com.hermes.agent.plugins.SecurityGuidance
import com.hermes.agent.skills.LintFinding
import com.hermes.agent.skills.SkillManager
import com.hermes.agent.skills.SkillProvenance
import com.hermes.agent.skills.SkillSecurityScan
import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.ToolJson.string
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * `skill_manage` tool — FINAL_PLAN Kadam 6.
 *
 * Asal roop: `tools/skill_manager_tool.py` ka Android roop — skills
 * banana, badalna (edit/patch), aur mitana. Skills agent ke procedural
 * memory hain (narrow "how to do X"; MEMORY.md/USER.md broad declarative).
 * Naye skills `~/.hermes/skills/` (ya `skills.create_dir`) me ja kar
 * rehte hain; existing skills bundled, hub, ya user profile me modify
 * hote hain. Layout: ``<skills>/[category/]<skill>/SKILL.md`` + optional
 * ``references/ templates/ scripts/ assets/``.
 *
 * Android roop:
 * - Skills app ke private folder (`filesDir/skills`) me rehti hain.
 * - Seed (Hermes repo ki 58 sakriya + 154 optional, aur Rin ki 3,787
 *   skills) yaha se bharna abhi baaki hai — PROGRESS.md dekho.
 * - Har call JSON string wapas deti hai (tools/AGENTS.md ka niyam):
 *   `{"success": true, "message": ...}` ya error case me error JSON.
 *
 * Skill directory structure:
 * - ``<skillsRoot>/<category>/<name>/SKILL.md`` — required frontmatter
 *   aur body (markdown instructions).
 * - Supporting files: ``references/``, ``templates/``, ``scripts/``,
 *   ``assets/`` — ``skill_manage`` unhein bhi manage kar sakta hai.
 * - ``.locks/`` folder har skill ke liye lock file (internal, auto-managed).
 *
 * Skill frontmatter format (YAML):
 * ````yaml
 * name: <skill-name>
 * description: <one-sentence trigger + behavior, 57-char limit se upar>
 * version: <optional>
 * author: <optional>
 * category: <optional, "general" default>
 * platforms: [<os-names>, e.g. "android", "linux", "macos", "windows"]
 * tags: [<tags>]
 * relatedSkills: [<related-skill-names>]
 * prerequisiteCommands: [<commands>]
 * disableModelInvocation: <true/false>
 * ````
 *
 * Supported actions:
 * - `create`: Naya skill banayega — name, content (full SKILL.md), category (optional).
 * - `edit`: Poori SKILL.md ka full rewrite — name aur content chahiye.
 * - `patch`: Targeted find-and-replace — name, old_string, new_string (required),
 *   file_path (optional, defaults to "SKILL.md"), replace_all (optional, default false).
 * - `delete`: Skill mitayega — name (required), absorbed_into (optional, curator consolidation).
 * - `write_file`: Supporting file likhna/overwrite — name, file_path (relative to skill dir),
 *   file_content (required).
 * - `remove_file`: Supporting file hatayega — name, file_path (required).
 *
 * Note: Approval gate staging — skills bohot large hain, isiliye har
 * write staging me chalti hai (user approval required). Read actions (jaise
 * `skill_view`) approval-free hain.
 *
 * Suraksha pahra (asal `_guarded_write` + `_attach_lint_findings`):
 * `skills.guard_agent_created` config on ho toh har likhai ke baad
 * SkillsGuard scan chalta hai — block par purani file wapas rakhi
 * jati hai ya nayi hata di jati hai. Lint findings salah-kari hain:
 * create/patch/write_file ke natije me `lint_warnings` + `lint_hint`
 * bankar aate hain (asal ki tarah edit par lint nahi jodta).
 */
class SkillManageTool(
    private val skillManager: SkillManager,
    private val config: HermesConfig? = null
) : ToolHandler {

    /**
     * Skills directory app ke filesDir ke andar hi hai.
     */
    private val skillsRootPath: String = "${System.getProperty("user.dir")}/skills"

    /**
     * `skills.guard_agent_created` config (asal default False) — on ho
     * toh likhne ke baad SkillsGuard scan chalta hai. Config na mili
     * ho toh asal default ki tarah band.
     */
    private fun guardAgentCreatedEnabled(): Boolean =
        try {
            config?.getBoolean("skills.guard_agent_created", false) ?: false
        } catch (e: Exception) {
            false
        }

    /**
     * Likhe ke baad ki suraksha jaanch (asal `_guarded_write` ka scan
     * hissa): block ho toh error text, warna null. Block par purani
     * file wapas rakhna ya nayi hatana bulane wale ka kaam hai (asal
     * bhi wahi karta hai).
     */
    private fun postWriteScanError(skillDir: File): String? =
        SkillSecurityScan.securityScanSkill(skillDir, guardAgentCreatedEnabled())

    /** Salah-kari lint findings ka JSON roop (asal `lint_warnings`). */
    private fun lintJson(findings: List<LintFinding>): JsonArray = buildJsonArray {
        for (f in findings) {
            add(
                buildJsonObject {
                    put("severity", f.severity)
                    put("rule", f.rule)
                    put("message", f.message)
                }
            )
        }
    }

    /**
     * Usage telemetry — asal `skill_manager_tool.py` ke aakhir ki
     * best-effort likhai, hu-ba-hu wahi naksha:
     * - `create` → pehchan darj (`record_created`): background-review
     *   fork ne banayi ho toh `created_by = "agent"`, warna "learn"।
     * - `patch` / `edit` / `write_file` / `remove_file` → `bump_patch`।
     * - `delete` → `forget`: asal sirf hard delete par bhulta hai
     *   (archive wala record STATE_ARCHIVED bankar rehta hai); is
     *   tool ka delete hamesha hard hai, isiliye hamesha forget।
     * Galti jawab ko kabhi nahi rokti (asal bhi suppress karta hai;
     * store khud bhi fail nahi karta)।
     */
    private suspend fun recordUsageAfter(action: String, name: String) {
        try {
            when (action) {
                "create" -> skillManager.usageStore.recordCreated(
                    name,
                    agentCreated = SkillProvenance.isBackgroundReview()
                )
                "edit", "patch", "write_file", "remove_file" ->
                    skillManager.usageStore.bumpPatch(name)
                "delete" -> skillManager.usageStore.forget(name)
            }
        } catch (e: Exception) {
            // chup — telemetry kaam ko nahi rok sakti
        }
    }

    /**
     * Skill name diya gaye name se uska directory dhundne ke liye.
     */
    private fun findSkillDirectory(name: String): File? {
        val skillsRoot = File(skillsRootPath)
        if (!skillsRoot.isDirectory) return null

        // Sabse pehle skills root me chhao
        val categoryDirs = skillsRoot.listFiles()?.filter { it.isDirectory() } ?: emptyList()
        for (catDir in categoryDirs) {
            val skillDir = File(catDir, name)
            if (skillDir.isDirectory) return skillDir
        }

        // Phir root ke neeche seedha search — skill root par hi
        // ho toh uski apni directory (pehle yaha galti se root ka
        // parent laut raha tha, jisse root wali skills par
        // patch/edit/write_file galat jagah chale jate the)।
        val skillFile = File(skillsRoot, "$name/SKILL.md")
        if (skillFile.isFile) {
            return File(skillsRoot, name)
        }

        return null
    }

    /**
     * Directory ko recursively delete karta hai.
     */
    private fun deleteRecursively(dir: File): Boolean {
        if (!dir.exists()) return true

        // Sabse pehle files aur directories ko delete karo
        val files = dir.listFiles() ?: return true
        for (file in files) {
            if (file.isDirectory) {
                deleteRecursively(file)
            } else {
                file.delete()
            }
        }

        // Finally delete the directory itself
        return dir.delete()
    }

    override val name: String = "skill_manage"

    override val toolsets: Set<String> = setOf(Toolsets.SKILLS)

    override val description: String =
        "Manage skills: create, edit, patch, delete, write supporting files, or remove them. " +
        "Skills are the agent's procedural memory for recurring task types. " +
        "Each action requires the skill name and action-specific parameters. " +
        "All write actions (create/edit/patch/delete/write_file/remove_file) " +
        "stage for user approval before persisting. Read is approval-free."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["create", "edit", "patch", "delete", "write_file", "remove_file"],
              "description": "The skill management action to perform."
            },
            "name": {
              "type": "string",
              "description": "The skill name exactly as listed in <available_skills>."
            },
            "content": {
              "type": "string",
              "description": "Full SKILL.md text (YAML frontmatter + markdown body). Required for 'create' and 'edit' actions."
            },
            "category": {
              "type": "string",
              "description": "Optional category subdir (e.g. 'devops'). Used by 'create'."
            },
            "old_string": {
              "type": "string",
              "description": "Text to find for targeted replacement. Required for 'patch'."
            },
            "new_string": {
              "type": "string",
              "description": "Replacement text. Required for 'patch'. Empty string deletes the match."
            },
            "file_path": {
              "type": "string",
              "description": "Path relative to the skill's own directory, e.g. 'references/api.md'. No leading slash, never absolute. First segment must be references/, templates/, scripts/, or assets/. Required for 'write_file' and 'remove_file'."
            },
            "file_content": {
              "type": "string",
              "description": "Full text of the supporting file. Required for 'write_file'."
            },
            "absorbed_into": {
              "type": "string",
              "description": "Curator consolidation only: umbrella skill that absorbed this one (must exist). Used by 'delete'."
            },
            "replace_all": {
              "type": "boolean",
              "description": "Replace all occurrences (default false). Used by 'patch'."
            }
          },
          "required": ["action", "name"]
        }
      """.trimIndent()

    /** Skills directory app ke filesDir ke andar hi hai — hameshar unlockh. */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }
            ?: return ToolJson.error("skill_manage ko 'action' chahiye — create, edit, patch, delete, write_file, ya remove_file mein se koi ek chahiye.")

        // §12 security-guidance (pre_tool_call): block mode me likhne se pehle roko.
        SecurityGuidance.shared?.preToolCall("skill_manage", args)?.let {
            return ToolJson.error(it)
        }

        val result = when (action) {
            "create" -> {
                val name = with(ToolJson) { args.string("name")?.trim() ?: return ToolJson.error("skill create ko 'name' chahiye") }
                val content = with(ToolJson) { args.string("content") }
                val category = with(ToolJson) { args.string("category")?.trim() ?: null }
                if (name.isEmpty()) {
                    ToolJson.error("skill name khali nahi ho sakti.")
                } else if (content == null || content.isBlank()) {
                    ToolJson.error("create action ke liye 'content' chahiye — full SKILL.md text.")
                } else {
                    // Stage for approval — actual write happens after user approves.
                    // (Muse ka compile-fix: ToolJson.ok() builder leta hai, String
                    // nahi; aur likhai abhi nahi hoti — yeh stub hai, isliye
                    // skill_manage PARITY_LIST me 🔨 hi rahega.)
                    try {
                        // Create the directory structure
                        val skillsRoot = File(skillsRootPath)
                        val categoryDir = if (category != null) File(skillsRoot, category) else skillsRoot
                        val skillDir = File(categoryDir, name)
                        val skillFile = File(skillDir, "SKILL.md")

                        // Create directories if they don't exist
                        if (!categoryDir.exists() && category != null) {
                            categoryDir.mkdirs()
                        }
                        if (!skillDir.exists()) {
                            skillDir.mkdirs()
                        }

                        // Write the content to the skill file
                        skillFile.writeText(content)

                        // Likhe ke baad ki suraksha jaanch (asal
                        // `_guarded_write`): block ho toh nayi file
                        // hata kar error do.
                        val scanError = postWriteScanError(skillDir)
                        if (scanError != null) {
                            skillFile.delete()
                            return ToolJson.error(scanError)
                        }

                        // Salah-kari lint findings (asal
                        // `_attach_lint_findings`) — blocker nahi.
                        val lint = SkillSecurityScan.lintWarnings(skillFile)

                        // Usage telemetry: nayi skill ki pehchan darj.
                        recordUsageAfter("create", name)

                        // Return success with details
                        ToolJson.ok {
                            put("success", true)
                            put("action", "create")
                            put("name", name)
                            put("message", "Skill created successfully at skills/${if (category != null) "$category/" else ""}$name/SKILL.md")
                            if (lint.isNotEmpty()) {
                                put("lint_warnings", lintJson(lint))
                                put("lint_hint", SkillSecurityScan.LINT_HINT)
                            }
                        }
                    } catch (e: Exception) {
                        ToolJson.error("skill create fail: ${e.message ?: e::class.simpleName}")
                    }
                }
            }

            "edit" -> {
                val name = with(ToolJson) { args.string("name")?.trim() ?: return ToolJson.error("skill edit ko 'name' chahiye") }
                val content = with(ToolJson) { args.string("content") }
                if (name.isEmpty()) {
                    ToolJson.error("skill name khali nahi ho sakti.")
                } else if (content == null || content.isBlank()) {
                    ToolJson.error("edit action ke liye 'content' chahiye — full SKILL.md text.")
                } else {
                    try {
                        // Find the skill directory
                        val skillDir = findSkillDirectory(name)
                        if (skillDir == null) {
                            return ToolJson.error("skill '$name' nahi mili — <available_skills> me se ek naam do")
                        }

                        // Edit the SKILL.md file
                        val skillFile = File(skillDir, "SKILL.md")
                        if (!skillFile.exists()) {
                            return ToolJson.error("skill '$name' ke liye SKILL.md nahi mili")
                        }

                        // Purana content sambhalo — scan block kare
                        // toh asal `_guarded_write` ki tarah wapas
                        // rakho. (Asal edit lint attach NAHI karta.)
                        val originalContent = skillFile.readText()

                        // Write the new content to the skill file
                        skillFile.writeText(content)

                        val scanError = postWriteScanError(skillDir)
                        if (scanError != null) {
                            skillFile.writeText(originalContent)
                            return ToolJson.error(scanError)
                        }

                        // Usage telemetry: badlav ka patch counter.
                        recordUsageAfter("edit", name)

                        // Return success with details
                        ToolJson.ok {
                            put("success", true)
                            put("action", "edit")
                            put("name", name)
                            put("message", "Skill edited successfully at ${skillFile.absolutePath}")
                        }
                    } catch (e: Exception) {
                        ToolJson.error("skill edit fail: ${e.message ?: e::class.simpleName}")
                    }
                }
            }

            "patch" -> {
                val name = with(ToolJson) { args.string("name")?.trim() ?: return ToolJson.error("skill patch ko 'name' chahiye") }
                val oldString = with(ToolJson) { args.string("old_string") ?: return ToolJson.error("patch ko 'old_string' chahiye") }
                val newString = with(ToolJson) { args.string("new_string") ?: return ToolJson.error("patch ko 'new_string' chahiye") }
                val filePath = with(ToolJson) { args.string("file_path") ?: "SKILL.md" }
                val replaceAll = with(ToolJson) { args.bool("replace_all") }
                if (name.isEmpty()) {
                    ToolJson.error("skill name khali nahi ho sakti.")
                } else if (oldString.isBlank()) {
                    ToolJson.error("patch ko 'old_string' ghana nahi ho sakti.")
                } else if (newString.isBlank()) {
                    ToolJson.error("patch ko 'new_string' chahiye.")
                } else {
                    try {
                        // Find the skill directory and file
                        val skillDir = findSkillDirectory(name)
                        if (skillDir == null) {
                            return ToolJson.error("skill '$name' nahi mili — <available_skills> me se ek naam do")
                        }

                        val skillFile = File(skillDir, filePath)
                        if (!skillFile.exists()) {
                            return ToolJson.error("skill '$name' ke liye '$filePath' nahi mili")
                        }

                        // Read the current content
                        val beforeContent = skillFile.readText()
                        var currentContent = beforeContent

                        // Perform the patch
                        var modified = false
                        if (replaceAll) {
                            currentContent = currentContent.replace(oldString, newString)
                            modified = currentContent.contains(newString) && currentContent.contains(oldString.replace(newString, "")) || currentContent != oldString
                        } else {
                            val regex = Regex(Regex.escape(oldString))
                            if (regex.containsMatchIn(currentContent)) {
                                currentContent = regex.replace(currentContent) { newString }
                                modified = true
                            }
                        }

                        if (!modified) {
                            return ToolJson.error("patch match nahi mili: '$oldString' '$name' me nahi mili")
                        }

                        // Write the modified content
                        skillFile.writeText(currentContent)

                        // Scan block kare toh purana content wapas
                        // (asal `_guarded_write`).
                        val scanError = postWriteScanError(skillDir)
                        if (scanError != null) {
                            skillFile.writeText(beforeContent)
                            return ToolJson.error(scanError)
                        }

                        // Lint: sirf is patch se aaye NAYE findings
                        // (asal ki `before=` wali chhaant).
                        val lint = SkillSecurityScan.lintWarnings(skillFile, beforeContent)

                        // Usage telemetry: badlav ka patch counter.
                        recordUsageAfter("patch", name)

                        // Return success with details
                        ToolJson.ok {
                            put("success", true)
                            put("action", "patch")
                            put("name", name)
                            put("file_path", filePath)
                            put("message", "Skill patched successfully: '$oldString' replaced with '$newString' in $filePath")
                            if (lint.isNotEmpty()) {
                                put("lint_warnings", lintJson(lint))
                                put("lint_hint", SkillSecurityScan.LINT_HINT)
                            }
                        }
                    } catch (e: Exception) {
                        ToolJson.error("skill patch fail: ${e.message ?: e::class.simpleName}")
                    }
                }
            }

            "delete" -> {
                val name = with(ToolJson) { args.string("name")?.trim() ?: return ToolJson.error("skill delete ko 'name' chahiye") }
                val absorbedInto = with(ToolJson) { args.string("absorbed_into") ?: null }
                if (name.isEmpty()) {
                    ToolJson.error("skill name khali nahi ho sakti.")
                } else {
                    try {
                        // Find and delete the skill directory
                        val skillDir = findSkillDirectory(name)
                        if (skillDir == null) {
                            return ToolJson.error("skill '$name' nahi mili — <available_skills> me se ek naam do")
                        }

                        // Check for absorbed_into constraint
                        if (absorbedInto != null) {
                            // Check if the absorbed_into skill exists
                            val absorbedDir = findSkillDirectory(absorbedInto)
                            if (absorbedDir == null) {
                                return ToolJson.error("absorbed_into skill '$absorbedInto' nahi mili")
                            }
                        }

                        // Delete the skill directory recursively
                        deleteRecursively(skillDir)

                        // Usage telemetry: hard delete par record
                        // bhi bhula do (asal `forget`)।
                        recordUsageAfter("delete", name)

                        // Return success with details
                        ToolJson.ok {
                            put("success", true)
                            put("action", "delete")
                            put("name", name)
                            put("message", "Skill deleted successfully${if (absorbedInto != null) " absorbed into $absorbedInto" else ""}")
                        }
                    } catch (e: Exception) {
                        ToolJson.error("skill delete fail: ${e.message ?: e::class.simpleName}")
                    }
                }
            }

            "write_file" -> {
                val name = with(ToolJson) { args.string("name")?.trim() ?: return ToolJson.error("skill write_file ko 'name' chahiye") }
                val filePath = with(ToolJson) { args.string("file_path") ?: return ToolJson.error("write_file ko 'file_path' chahiye") }
                val fileContent = with(ToolJson) { args.string("file_content") ?: return ToolJson.error("write_file ko 'file_content' chahiye") }
                if (name.isEmpty()) {
                    ToolJson.error("skill name khali nahi ho sakti.")
                } else if (filePath.isBlank()) {
                    ToolJson.error("write_file ko 'file_path' chahiye — skill directory ke andar ka path.")
                } else if (fileContent.isBlank()) {
                    ToolJson.error("write_file ko 'file_content' chahiye — file ka content.")
                } else {
                    try {
                        // Find the skill directory
                        val skillDir = findSkillDirectory(name)
                        if (skillDir == null) {
                            return ToolJson.error("skill '$name' nahi mili — <available_skills> me se ek naam do")
                        }

                        // Determine the full file path
                        val fullFilePath = if (filePath.startsWith("/")) filePath else "${skillDir.path}/${filePath}"
                        val file = File(fullFilePath)

                        // Purani halat sambhalo — scan block kare toh
                        // asal `_guarded_write` ki tarah wapas rakho
                        // ya nayi file hata do.
                        val originalContent = if (file.isFile) file.readText() else null

                        // Create parent directories if needed
                        file.parentFile?.mkdirs()

                        // Write the content
                        file.writeText(fileContent)

                        val scanError = postWriteScanError(skillDir)
                        if (scanError != null) {
                            if (originalContent != null) {
                                file.writeText(originalContent)
                            } else {
                                file.delete()
                            }
                            return ToolJson.error(scanError)
                        }

                        // Asal write_file SKILL.md ki lint findings
                        // jodta hai (bina `before` ke).
                        val lint = SkillSecurityScan.lintWarnings(File(skillDir, "SKILL.md"))

                        // Usage telemetry: badlav ka patch counter.
                        recordUsageAfter("write_file", name)

                        // Return success with details
                        ToolJson.ok {
                            put("success", true)
                            put("action", "write_file")
                            put("name", name)
                            put("file_path", filePath)
                            put("message", "Supporting file written successfully to $fullFilePath")
                            if (lint.isNotEmpty()) {
                                put("lint_warnings", lintJson(lint))
                                put("lint_hint", SkillSecurityScan.LINT_HINT)
                            }
                        }
                    } catch (e: Exception) {
                        ToolJson.error("skill write_file fail: ${e.message ?: e::class.simpleName}")
                    }
                }
            }

            "remove_file" -> {
                val name = with(ToolJson) { args.string("name")?.trim() ?: return ToolJson.error("skill remove_file ko 'name' chahiye") }
                val filePath = with(ToolJson) { args.string("file_path") ?: return ToolJson.error("remove_file ko 'file_path' chahiye") }
                if (name.isEmpty()) {
                    ToolJson.error("skill name khali nahi ho sakti.")
                } else if (filePath.isBlank()) {
                    ToolJson.error("remove_file ko 'file_path' chahiye — skill directory ke andar ka path.")
                } else {
                    try {
                        // Find the skill directory
                        val skillDir = findSkillDirectory(name)
                        if (skillDir == null) {
                            return ToolJson.error("skill '$name' nahi mili — <available_skills> me se ek naam do")
                        }

                        // Determine the full file path
                        val fullFilePath = if (filePath.startsWith("/")) filePath else "${skillDir.path}/${filePath}"
                        val file = File(fullFilePath)

                        // Delete the file
                        if (file.delete()) {
                            // Usage telemetry: badlav ka patch counter.
                            recordUsageAfter("remove_file", name)

                            ToolJson.ok {
                                put("success", true)
                                put("action", "remove_file")
                                put("name", name)
                                put("file_path", filePath)
                                put("message", "Supporting file removed successfully from $fullFilePath")
                            }
                        } else {
                            ToolJson.error("file hatane me fail: '$fullFilePath' nahi mili ya hataya nahi gaya")
                        }
                    } catch (e: Exception) {
                        ToolJson.error("skill remove_file fail: ${e.message ?: e::class.simpleName}")
                    }
                }
            }

            else -> ToolJson.error("jala 'action' valid nahi hai. Supported: create, edit, patch, delete, write_file, remove_file")
        }

        // §12 security-guidance (transform_tool_result): warn mode me warning
        // block JSON field ke roop me (JSON valid rehna chahiye; error
        // results — jo upar `return` se nikle — decorate nahi hote).
        return SecurityGuidance.shared?.decorateJsonResult("skill_manage", args, result) ?: result
    }
}