package com.hermes.agent.memory

/**
 * Memory guidance — FINAL_PLAN Kadam 4.
 *
 * Asal roop: `agent/prompt_builder.py` ka `build_memory_guidance()`
 * (notes/memory-persona §5). Yeh hidayat prompt me **hu-ba-hu** chahiye —
 * warna yaado ka swabhaav badal jayega. Isiliye yaha ka text Python wale
 * se akshar-dar-akshar milaya gaya hai, anuvaad nahi kiya gaya.
 *
 * `skillManageAvailable` — asal me skill likhne ka rasta (skill_manage)
 * ho toh pehla roop, na ho toh dusra. Is app me skill likhna BAAD ME hai
 * (FINAL_PLAN §7 — pehle sirf padhna, Kadam 6), isiliye abhi `false`
 * chalega; Kadam 6 ke baad jab skill-write aayega toh yeh `true` hoga.
 */
object MemoryGuidance {

    fun buildMemoryGuidance(
        memoryEnabled: Boolean = true,
        profileEnabled: Boolean = true,
        skillManageAvailable: Boolean = false
    ): String {
        if (!memoryEnabled && !profileEnabled) return ""
        val frame = if (memoryEnabled) {
            "You have persistent memory, carried across sessions and loaded " +
                "into each new session's context; the memory tool's schema defines what belongs there. "
        } else {
            "You have a persistent user profile, carried across sessions and " +
                "loaded into each new session's context; save durable facts about the user with the " +
                "memory tool (target='user') — the built-in notes store is disabled, so never target='memory'. "
        }
        val skillRouting = if (skillManageAvailable) {
            "Skills come first: when you learn something while doing a task — a " +
                "procedure, a pitfall, and the user's preferences and corrections " +
                "for that kind of work — record it in the skill you used or built " +
                "for the task (skill_manage), where it loads only when relevant. "
        } else {
            "Task-specific knowledge — procedures, pitfalls, and the user's preferences " +
                "and corrections for that kind of work — belongs in skills, not in memory, " +
                "even when skill writing is unavailable. "
        }
        return frame + skillRouting + (
            "Memory is the narrow exception for facts that apply to EVERY " +
                "session regardless of task (who the user is, environment facts, " +
                "standing conventions with no task home); it has a hard character " +
                "budget, so when it fills, replace or consolidate stale entries " +
                "rather than skipping the save. Write entries as declarative facts, " +
                "not instructions to yourself: 'User prefers concise responses' ✓ — " +
                "'Always respond concisely' ✗ (imperative phrasing gets re-read as " +
                "a directive in later sessions and can override the user's current " +
                "request). A fact stale within a week belongs in session history; " +
                "procedures and workflows belong in skills."
            )
    }

    /** Dono store chalu hon par — prompt_builder.py ka MEMORY_GUIDANCE. */
    val MEMORY_GUIDANCE: String
        get() = buildMemoryGuidance(memoryEnabled = true, profileEnabled = true)

    /** Sirf user profile chalu ho par — prompt_builder.py ka USER_PROFILE_GUIDANCE. */
    val USER_PROFILE_GUIDANCE: String
        get() = buildMemoryGuidance(memoryEnabled = false, profileEnabled = true)
}
