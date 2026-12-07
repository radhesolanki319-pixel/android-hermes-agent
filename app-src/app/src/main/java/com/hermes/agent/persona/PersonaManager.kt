package com.hermes.agent.persona

/**
 * Persona — FINAL_PLAN Kadam 7 me banega.
 *
 * Asal roop: `persona_config.py` + SOUL.md (notes/memory-persona §2).
 * Asal system env + `persona.yaml` par tika hai, isiliye dono roop
 * chalenge taaki bani hui pehchan waisi ki waisi aa jaye.
 *
 * Gemini-3-only wala chhupa niyam (`agent/agent_init.py`) yaha code me
 * chhupa NAHI hoga — ek saaf on/off setting hogi jo user band kar sake
 * (FINAL_PLAN §2).
 */
data class Persona(
    val agentName: String,
    val userName: String? = null,
    val tone: String? = null,
    val language: String? = null,
    /** Gemini-3-only niyam — saaf config, default band. */
    val geminiOnlyRuleEnabled: Boolean = false
)

class PersonaManager {

    /** TODO Kadam 7: settings / persona.yaml / SOUL.md se persona load karna. */
    suspend fun load(): Persona {
        TODO("FINAL_PLAN Kadam 7 — persona abhi nahi bana")
    }

    /** TODO Kadam 7: pehchan wala prompt-block banana. */
    fun buildPromptBlock(persona: Persona): String {
        TODO("FINAL_PLAN Kadam 7 — persona prompt-block abhi nahi bana")
    }
}
