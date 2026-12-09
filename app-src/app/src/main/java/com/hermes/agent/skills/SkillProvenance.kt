package com.hermes.agent.skills

/**
 * Skill likhai ki pehchan (write-origin) — asal
 * `tools/skill_provenance.py` ka Android roop।
 *
 * Background-review fork ki likhai aam (foreground, user ke
 * kehne par chali) likhai se alag rakhi jati hai: curator sirf
 * unhi skills ki dekh-rekh karta hai jo review fork ne khud
 * banayi hon; user ke kehne par bani skill user ki hai। Isi
 * pehchan se `SkillUsageStore.recordCreated` ka `created_by`
 * banta hai — review fork se bani toh "agent", warna "learn"।
 *
 * Asal me yeh ek ContextVar hai jo `run_agent.py` har tool loop
 * se pehle bandhta hai। Android roop me abhi sirf dhancha hai:
 * ek process-wise jhanda, default [FOREGROUND]। BackgroundReview
 * jab apna tool loop chalaye, use iske aas-paas
 * [setCurrentWriteOrigin] / [resetCurrentWriteOrigin] bandhna
 * hoga — woh wiring HermesAgent/BackgroundReview ke saath
 * aayegi; tab tak har likhai foreground ginni jayegi, jo asal
 * ke aam (gair-review) raaste ke liye hu-ba-hu sahi hai।
 */
object SkillProvenance {

    /** Aam likhai — user ke kehne par chala agent (asal default)। */
    const val FOREGROUND: String = "foreground"

    /** Background-review fork ki likhai (asal `BACKGROUND_REVIEW`)। */
    const val BACKGROUND_REVIEW: String = "background_review"

    @Volatile
    private var currentOrigin: String = FOREGROUND

    /** Abhi bandhi hui pehchan — kuch bandha na ho toh [FOREGROUND]। */
    fun currentWriteOrigin(): String = currentOrigin.ifBlank { FOREGROUND }

    /** Pehchan bandho; wapas mila token [resetCurrentWriteOrigin] ko do। */
    fun setCurrentWriteOrigin(origin: String): String {
        val previous = currentOrigin
        currentOrigin = origin.ifBlank { FOREGROUND }
        return previous
    }

    /** [setCurrentWriteOrigin] ke token se purani pehchan wapas rakho। */
    fun resetCurrentWriteOrigin(token: String) {
        currentOrigin = token.ifBlank { FOREGROUND }
    }

    /** Kya chal raha kaam background-review fork ka hai (asal `is_background_review`)। */
    fun isBackgroundReview(): Boolean = currentWriteOrigin() == BACKGROUND_REVIEW
}
