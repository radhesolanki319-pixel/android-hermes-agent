package com.hermes.agent.skills

/**
 * Skills reader — FINAL_PLAN Kadam 6 me banega (pehle sirf PADHNA).
 *
 * Asal roop: `skills/` ka SKILL.md format (agentskills.io standard,
 * notes/skills §5). Format NAHI badlega — is repo ki skills aur Rin ki
 * 3,786 skills waise ki waise chalengi.
 *
 * Skill khud banana/sudhaarna BAAD ME hai, user ki saaf anumati ke saath.
 */
data class Skill(
    val name: String,
    val description: String,
    /** SKILL.md ka poora path phone par. */
    val path: String
)

class SkillManager {

    /**
     * TODO Kadam 6: skills folder ka scan, frontmatter (YAML) padhna,
     * index bana kar system prompt ke <available_skills> block me jodna,
     * aur jo skill phone par chal hi nahi sakti uski chhaant.
     */
    suspend fun loadIndex(): List<Skill> {
        TODO("FINAL_PLAN Kadam 6 — skills reader abhi nahi bana")
    }

    /** TODO Kadam 6: skill_view tool ka kaam — ek skill ki poori detail. */
    suspend fun view(skill: Skill): String {
        TODO("FINAL_PLAN Kadam 6 — skill_view abhi nahi bana")
    }
}
