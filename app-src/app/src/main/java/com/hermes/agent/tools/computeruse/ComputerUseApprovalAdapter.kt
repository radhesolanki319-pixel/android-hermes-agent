package com.hermes.agent.tools.computeruse

import com.hermes.agent.tools.ApprovalGate

/**
 * `computer_use` ki anumati ko app ke asal ApprovalGate se
 * jodne wala adapter — asal me bhi computer_use ka gate wahi
 * shared `tools.approval` hota hai, scope key `cua:<action>:<mode>`
 * ke saath.
 *
 * Gate khud bypass (yolo/mode off), session/always grants aur
 * human wait sambhalta hai; yaha sirf uska natija asal choice
 * shabdon ("once"/"session"/"always"/"deny") me badla jata hai.
 * Gate ke apne store me patternKey wahi scope key hai, isliye
 * grants do jagah nahi bikharten — tool ka apna store sirf tab
 * kaam aata hai jab koi aur (halka) callback bandha gaya ho.
 *
 * Wiring: HermesApp isey bana kar `ComputerUseTool` ko dega
 * (registry ke gate ke saath).
 */
class ComputerUseApprovalAdapter(
    private val gate: ApprovalGate
) : ComputerUseApproval {
    override suspend fun request(sessionId: String, scopeKey: String, description: String): String {
        val outcome = gate.requestApproval(
            toolName = "computer_use",
            summary = description,
            argsJson = "{}",
            sessionId = sessionId,
            description = description,
            patternKey = scopeKey,
            patternKeys = listOf(scopeKey)
        )
        if (!outcome.approved) return "deny"
        return outcome.choice ?: "once"
    }
}
