package com.hermes.agent.skills

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.ToolJson.string
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.put

/**
 * `skill_view` tool — FINAL_PLAN Kadam 6.
 *
 * Asal roop: `tools/skill_manager_tool.py` ka `skill_view` — model
 * index (`<available_skills>` block) me se naam chun kar poori SKILL.md
 * padhta hai, phir usi vidhi se kaam karta hai. Har call JSON string
 * wapas deti hai (tools/AGENTS.md ka niyam): `{"success": true,
 * "name": ..., "content": ...}` — content me poori skill ka Markdown.
 *
 * Skill likhna (create/edit/patch/delete) yaha NAHI hai — woh BAAD ME
 * hai, user ki saaf anumati ke baad (FINAL_PLAN §2, notes/skills §5).
 * Isiliye is tool ka ek hi kaam hai: padhna.
 *
 * Usage telemetry (asal `_skill_view_with_bump`): safal view par
 * `bump_view` + `bump_use` dono lagte hain — dekhna hi skill ko
 * kaam ke liye load karna hai, isiliye woh use bhi gina jata hai
 * (curator ka stale timer `last_used_at` par chalta hai)। Naam
 * canonical (index wala) lagta hai, maanga hua nahi। Asal ka
 * repeat-view dedup stub yaha NAHI hai — woh task/session ki
 * pehchan mangta hai jo tool ke paas abhi nahi aati।
 */
class SkillTool(private val skillManager: SkillManager) : ToolHandler {

    override val name: String = "skill_view"

    override val toolsets: Set<String> = setOf(Toolsets.SKILLS)

    override val description: String =
        "Load a skill by name to get its full instructions. Use it when a " +
            "skill in <available_skills> matches or is partially relevant " +
            "to the task, then follow the skill's instructions."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "name": {
              "type": "string",
              "description": "The skill name exactly as listed in <available_skills>."
            }
          },
          "required": ["name"]
        }
    """.trimIndent()

    /** Skills folder app ke andar hi hai — hamesha uplabdh. */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val skillName = with(ToolJson) { args.string("name") }
            ?.trim()
            .orEmpty()
        if (skillName.isEmpty()) {
            return ToolJson.error("skill_view ko 'name' chahiye — <available_skills> me se ek naam do")
        }
        val content = try {
            skillManager.view(skillName)
        } catch (e: Exception) {
            return ToolJson.error("skill_view fail: ${e.message ?: e::class.simpleName}")
        } ?: return ToolJson.error(
            "galti: skill '$skillName' nahi mili — <available_skills> me se ek naam do"
        )
        // Safal view ki telemetry — asal ki tarah best-effort:
        // galti ho toh bhi jawab nahi rukta (store khud bhi
        // kabhi fail nahi karta)।
        try {
            val resolvedName = skillManager.findSkill(skillName)?.name ?: skillName
            skillManager.usageStore.bumpView(resolvedName)
            skillManager.usageStore.bumpUse(resolvedName)
        } catch (e: Exception) {
            // chup — telemetry jawab ko nahi rok sakti
        }
        return ToolJson.ok {
            put("name", skillName)
            put("content", content)
        }
    }
}
