package com.hermes.agent.memory

import com.hermes.agent.providers.ChatMessageDto

/**
 * Built-in memory provider — PARITY_LIST §3.
 *
 * [MemoryStore] (file-backed MEMORY.md / USER.md) ka
 * [MemoryProvider] contract wala roop: naam "builtin", hamesha
 * uplabdh. Asal design me bhi built-in store core hai — manager
 * ke paas woh hamesha pehle rehta hai aur bahari provider uske
 * SAATH judta hai, uski jagah nahi leta.
 *
 * Vyavhaar aaj ke seedhe-store wale raaste se hu-ba-hu wahi:
 * - Recall system-prompt snapshot se aata hai, isliye
 *   [systemPromptBlock] hi iska recall hai aur [prefetch] khaali
 *   hai (asal built-in bhi query-prefetch nahi karta — poora
 *   snapshot hi prompt me jata hai).
 * - Likhai `memory` tool se turant file me persist hoti hai,
 *   isliye [syncTurn] me kuch karna nahi hai.
 * - `memory` tool ek CORE tool hai (MemoryTool) — asal me bhi
 *   woh provider se nahi aata aur core tool naam provider tool
 *   se kabhi nahi harte; isliye [getToolSchemas] khaali hai.
 * - Store ki files app ke hermes home (filesDir) ke ANDAR hain,
 *   isliye [backupPaths] khaali hai (asal niyam: sirf home ke
 *   BAHAR wale paths aate hain).
 */
class BuiltinMemoryProvider(private val store: MemoryStore) : MemoryProvider {

    override val name: String = "builtin"

    /** Built-in store app ke andar hi hai — hamesha taiyaar. */
    override fun isAvailable(): Boolean = true

    /** Store ko disk se load karo (manager ensureLoaded bhi yahi karta hai). */
    override suspend fun initialize(sessionId: String, init: MemoryProviderInit) {
        store.loadFromDisk()
    }

    /**
     * Snapshot blocks — memory block pehle, user block baad me,
     * har ek apne enabled jhande ke saath (asal `_memory_parts`
     * ka kram). Dono hon toh "\n\n" se jude — manager/agent ka
     * jod bhi wahi hai, isliye antim prompt aaj jaisa hi banta hai.
     */
    override fun systemPromptBlock(): String {
        val parts = mutableListOf<String>()
        if (store.memoryEnabled) {
            store.formatForSystemPrompt(MemoryTarget.MEMORY)?.let { parts += it }
        }
        if (store.userProfileEnabled) {
            store.formatForSystemPrompt(MemoryTarget.USER)?.let { parts += it }
        }
        return parts.joinToString("\n\n")
    }

    /** Built-in ka recall snapshot block hai — alag prefetch nahi. */
    override fun prefetch(query: String, sessionId: String): String = ""

    /** Likhai memory tool se turant persist hoti hai — sync me kuch nahi. */
    override fun syncTurn(
        userContent: String,
        assistantContent: String,
        sessionId: String,
        messages: List<ChatMessageDto>?,
        turnAuthor: MemoryTurnAuthor?
    ) {
        // Kuch nahi — upar dekho.
    }

    /** `memory` tool core tool hai, provider ka tool nahi. */
    override fun getToolSchemas(): List<String> = emptyList()

    /**
     * Built-in khud store hai — apni likhai ka aaina use nahi
     * chahiye (asal manager bhi mirror sirf external providers
     * ko bhejta hai).
     */
    override fun onMemoryWrite(
        action: String,
        target: String,
        content: String,
        metadata: Map<String, String>
    ) {
        // Kuch nahi — upar dekho.
    }

    /** Store files hermes home ke andar hain — bahar wala path koi nahi. */
    override fun backupPaths(): List<String> = emptyList()
}
