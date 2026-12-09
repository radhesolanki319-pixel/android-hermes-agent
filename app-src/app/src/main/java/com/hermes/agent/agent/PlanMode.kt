package com.hermes.agent.agent

/**
 * Plan mode + learn prompt — trigger aur wiring (PARITY_LIST §1;
 * asal `agent/plan_prompt.py` + `agent/learn_prompt.py`).
 *
 * Asal design me koi engine nahi hai: har surface `/plan` / `/learn`
 * par [PlanPrompts] se bana prompt agent ko ek aam turn ki tarah
 * deti hai — system prompt aur history chhoote hi nahi. Android par
 * chat aur API dono seedha HermesAgent par aate hain, isliye wahi
 * surface-wala kaam yaha agent ke darwaze par hota hai: user ka
 * message `/plan` ya `/learn` se shuru ho toh turn ka user text
 * bane hue prompt se badal jata hai (aur wahi DB me save hota hai,
 * bilkul asal surface ke bheje turn ki tarah). Aam message par
 * [expand] null deta hai aur turn bilkul purana rehta hai.
 *
 * Plan approval: asal plan prompt turn ke ant me sirf "offer to
 * execute" kehta hai. Is app me woh offer `clarify` tool se pakka
 * sawal banta hai (choices: Execute / Revise / Discard). Jawab aane
 * par hi — aur sirf "Execute the plan" par — agent usi turn me
 * plan par amal karta hai; bina saaf jawab ke (timeout / cancel /
 * skip) amal kabhi nahi hota. Yeh hidayat [PLAN_APPROVAL_ADDENDUM]
 * me hai, jo sirf plan wale turn ke prompt ke aakhir me judti hai —
 * [PlanPrompts] ki akshar-ba-akshar asal strings alag, bina chhede
 * rehti hain.
 */
object PlanMode {

    /** Kis slash trigger se turn badla. */
    enum class Kind { PLAN, LEARN }

    /** Trigger ka natija — pehchan + bana hua prompt. */
    data class Expansion(val kind: Kind, val prompt: String)

    /**
     * Slash trigger mila toh turn ke liye bana prompt, warna null.
     * Sirf message ke SHURU ka token dekha jata hai (`/plan`,
     * `/learn` — chhota/bada akshar barabar); `/planet` jaisi
     * milti-julti shuruaat trigger nahi hai.
     */
    fun expand(userText: String): String? = detect(userText)?.prompt

    /** Trigger ki poori pehchan (jaanch/test ke liye). */
    fun detect(userText: String): Expansion? {
        val trimmed = userText.trimStart()
        if (!trimmed.startsWith("/")) return null
        val splitAt = trimmed.indexOfFirst { it.isWhitespace() }
        val token = if (splitAt < 0) trimmed else trimmed.substring(0, splitAt)
        val rest = if (splitAt < 0) "" else trimmed.substring(splitAt).trim()
        return when (token.lowercase()) {
            "/plan" -> Expansion(
                Kind.PLAN,
                PlanPrompts.buildPlanPrompt(rest) + PLAN_APPROVAL_ADDENDUM
            )
            "/learn" -> Expansion(Kind.LEARN, PlanPrompts.buildLearnPrompt(rest))
            else -> null
        }
    }

    /**
     * Android surface ka jod — plan save hone ke baad `clarify` se
     * manzuri ka sawal, aur jawab ke hisaab se amal. Asal prompt ke
     * "offer to execute" ko is app ke asal sawal-jawab raaste se
     * jodta hai; bina saaf "Execute the plan" jawab ke amal par
     * pakki rok hai.
     */
    private const val PLAN_APPROVAL_ADDENDUM = """

[Plan approval — this app's surface]
The plan-mode rules above say to offer execution without starting it.
On this surface that offer is a real question, asked through the
`clarify` tool:
- After saving the plan file, call `clarify` ONCE with a single
  question — "Plan saved — what should happen next?" — with choices,
  in this order: "Execute the plan", "Revise the plan",
  "Discard the plan".
- "Execute the plan" is the user's approval: read the saved plan
  file back and carry it out step by step in this same turn,
  following its tasks and verification steps. The plan-mode
  restrictions above no longer apply after this approval.
- "Revise the plan": ask one open-ended `clarify` question about
  what to change, update the saved plan file, briefly summarize
  what changed, then ask the approval question above again.
- "Discard the plan": do not execute anything. Confirm the plan
  was discarded and end the turn.
- If the clarify call ends without an explicit answer (outcome
  timed_out or cancelled, or the answer comes back skipped or
  unanswered), do NOT execute the plan. End the turn by telling
  the user the plan is saved at its path and is waiting for their
  approval.
Only an explicit "Execute the plan" answer authorizes execution —
never infer approval from silence.
"""
}
