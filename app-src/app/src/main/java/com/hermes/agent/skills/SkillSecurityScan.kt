package com.hermes.agent.skills

import java.io.File

/**
 * Skill likhne ke raaste ke pahredaar — PARITY_LIST §7.
 *
 * Asal roop: `tools/skill_manager_tool.py` ke do chhote sahayak jo
 * SkillsGuard / SkillLinter ko bulate hain:
 *
 * - [securityScanSkill] = asal `_security_scan_skill`: likhne ke BAAD
 *   ka scan, par sirf opt-in — jab `skills.guard_agent_created`
 *   config on ho (asal default False; terminal() wahi code bina
 *   pahre ke chalata hai). Block ho toh error string, warna null.
 *   "ask" verdict (dangerous findings) bhi error ke roop me aata hai
 *   taaki agent flagged content ke bina dobara koshish kar sake.
 * - [lintWarnings] = asal `_attach_lint_findings` ki findings chhaant:
 *   salah-kari authoring findings; `before` (likhne se pehle ka
 *   content) diya ho toh sirf wohi rules aate hain jo is likhai ne
 *   NAYE khade kiye — patch apni khinchi line ki report karta hai,
 *   skill ke khade (standing) findings ki poori list dobara nahi.
 *
 * Dono hi kabhi exception bahar nahi phenkte — asal bhi scan/lint ki
 * gadbad ko warning par rok kar likhai ko aage badhne deta hai.
 */
object SkillSecurityScan {

    /** Asal `_attach_lint_findings` ka `lint_hint` jumla, hu-ba-hu. */
    const val LINT_HINT: String =
        "The write succeeded. These are advisory authoring-convention findings " +
            "(not blockers) " +
            "— fix them with skill_manage(action='patch') to match Hermes skill standards."

    /**
     * Likhi hui skill dir ka post-write security scan.
     *
     * @return block hone par "Security scan blocked this skill (...)"
     *         wala error text (report ke saath), warna null.
     */
    fun securityScanSkill(skillDir: File, guardEnabled: Boolean): String? {
        if (!guardEnabled) return null
        return try {
            val result = SkillsGuard.scanSkill(skillDir, source = "agent-created")
            val decision = SkillsGuard.shouldAllowInstall(result)
            if (decision.allowed != true) {
                "Security scan blocked this skill (${decision.reason}):\n" +
                    SkillsGuard.formatScanReport(result)
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Ek SKILL.md file ki advisory lint findings; [before] diya ho toh
     * pehle se khade rules hata kar sirf naye wale.
     */
    fun lintWarnings(skillMd: File, before: String? = null): List<LintFinding> {
        return try {
            var findings = SkillLinter.lintSkill(skillMd)
            if (before != null) {
                val standing = SkillLinter.lintContent(before, skillMd.parentFile)
                    .map { it.rule }
                    .toSet()
                findings = findings.filter { it.rule !in standing }
            }
            findings
        } catch (e: Exception) {
            emptyList()
        }
    }
}
