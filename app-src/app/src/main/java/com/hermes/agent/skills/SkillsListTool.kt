package com.hermes.agent.skills

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `skills_list` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/skills_tool.py` ka `skills_list` — Tier 1 listing:
 * sirf naam + description (+ category); poori SKILL.md ke liye
 * `skill_view(name)`. Skills ka index system prompt me pehle se jata
 * hai (`SkillManager.buildSkillsBlock`), par tool ke roop me nahi tha
 * — model ab khud dobara soochi maang sakta hai (jaise kisi category
 * ko chhaan kar), bina poora system prompt dobara padhe.
 *
 * Plugin skills yaha nahi hain — asal me plugin se aane wali skills
 * Python code se milti hain, jo Android par chal hi nahi sakta
 * (PARITY_LIST §12); yaha sirf `filesDir/skills` ki skills.
 */
class SkillsListTool(private val skillManager: SkillManager) : ToolHandler {

    override val name: String = "skills_list"

    override val toolsets: Set<String> = setOf(Toolsets.SKILLS)

    override val description: String =
        "List available skills (name + description). Use skill_view(name) to load full content."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "category": {
              "type": "string",
              "description": "Optional category filter to narrow results"
            }
          },
          "required": []
        }
    """.trimIndent()

    /** Skills folder app ke andar hi hai — hamesha uplabdh. */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val category = with(ToolJson) { args.string("category") }
            ?.trim()
            .orEmpty()
        val index = try {
            skillManager.loadIndex()
        } catch (e: Exception) {
            return ToolJson.error("skills_list fail: ${e.message ?: e::class.simpleName}")
        }
        // Asal `_sort_skills`: (category, name) kram.
        var skills = index.skills.sortedWith(compareBy({ it.category }, { it.name }))
        if (category.isNotEmpty()) {
            skills = skills.filter { it.category == category }
        }
        if (skills.isEmpty()) {
            return ToolJson.ok {
                put("skills", buildJsonArray { })
                put("categories", buildJsonArray { })
                put("count", 0)
                put("message", "No skills found in skills/ directory.")
            }
        }
        val categories = skills.map { it.category }.distinct().sorted()
        return ToolJson.ok {
            put("skills", buildJsonArray {
                for (skill in skills) {
                    add(buildJsonObject {
                        put("name", skill.name)
                        put("description", skill.description)
                        put("category", skill.category)
                    })
                }
            })
            put("categories", JsonArray(categories.map { JsonPrimitive(it) }))
            put("count", skills.size)
            put("hint", "Use skill_view(name) to see full content, tags, and linked files")
        }
    }
}
