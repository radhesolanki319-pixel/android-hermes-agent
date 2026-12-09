package com.hermes.agent.memory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Memory ka turn-chakkar — FINAL_PLAN Kadam 4.
 *
 * Asal roop: `agent/system_prompt.py` ka `_memory_parts()` +
 * `run_agent.py` ke `commit_memory_session()` /
 * `_sync_external_memory_for_turn()` + `agent/turn_context.py` ka
 * nudge counter (notes/memory-persona §3).
 *
 * Ek turn ka chakkar (built-in store ke liye):
 * 1. Turn shuru (`beginTurn`): snapshot taaza (MemoryStore.beginTurn)
 *    + consolidation-failure budget reset. Prefetch alag se nahi —
 *    built-in store ka poora snapshot hi prompt ke volatile hisse
 *    me jata hai (system_prompt.py: `_memory_parts` — memory aur
 *    user blocks, har ek apne enabled jhande ke saath).
 * 2. Prompt: `buildSystemPromptParts()` — memory_guidance
 *    (hu-ba-hu, MemoryGuidance) + memory/user blocks. Yeh prompt
 *    ke VOLATILE hisse me jate hain — stable prefix (pehchan) se
 *    alag, taaki caching na toote.
 * 3. Turn ke beech: model `memory` tool se nayi yaad likh sakta
 *    hai (MemoryTool) — likhai turant file me persist hoti hai,
 *    snapshot agle turn tak freeze rehta hai.
 * 4. Turn khatm (`commitTurn`): kuch persist karna baaki nahi
 *    (likhai turant hoti hai). Nudge counter turn ki shuruaat
 *    par badhta hai (beginTurn).
 *
 * Session ka batwara: session ki baat-cheet (messages) aur lambi
 * yaad (memory store) ALAG hain (notes/memory-persona §4) — ek
 * session ki yaad dusre session me isliye nahi ghusti kyunki
 * memory store session-scoped hi nahi hai, woh user-scoped hai;
 * session-scoped cheez sirf baat-cheet hai, jo Room me alag
 * sessionId se bandhi hai.
 *
 * Bahari memory providers (holographic, byterover, retaindb) yaha
 * NAHI hain — FINAL_PLAN §7 drop list. `provider` config ka
 * default khaali = built-in only hai (khula sawal #5 ka jawab,
 * config_defaults.py se pakka).
 */
class MemoryManager(private val store: MemoryStore) {

    private val loadLock = Mutex()
    private var loaded = false

    /** Pehli baar files se load karo — ek baar hi (turn se pehle). */
    suspend fun ensureLoaded() {
        if (loaded) return
        loadLock.withLock {
            if (!loaded) {
                store.loadFromDisk()
                loaded = true
            }
        }
    }

    /**
     * Turn shuru: snapshot taaza + failure budget reset + nudge
     * counter badhao. Natija: is turn me memory-nudge dena hai ya nahi
     * (har 10ve user turn par true — turn_context.py `_tick_memory_nudge`).
     */
    suspend fun beginTurn(sessionId: String): Boolean {
        ensureLoaded()
        store.beginTurn()
        val count = (turnsSinceMemory[sessionId] ?: 0) + 1
        return if (count >= NUDGE_INTERVAL) {
            turnsSinceMemory[sessionId] = 0
            true
        } else {
            turnsSinceMemory[sessionId] = count
            false
        }
    }

    /**
     * Turn khatm: likhai pehle hi turant persist hoti hai, isliye
     * yaha kuch karna baaki nahi — sirf chakkar poora karne ka nishan.
     */
    fun commitTurn(sessionId: String) {
        // Kuch baaki nahi — MemoryStore ki likhai turant file me jati hai.
    }

    /**
     * Live turn me `memory` tool chal gaya — nudge counter reset,
     * taaki agla nudge/background-review poora interval baad aaye
     * (asal `tool_executor.py` ka reset: memory istemal hote hi
     * `_turns_since_memory = 0`).
     */
    fun noteMemorySaved(sessionId: String) {
        turnsSinceMemory[sessionId] = 0
    }

    /** Session badle toh nudge counter us session ka naya hoga. */
    fun onSessionSwitch() {
        // Nudge counter per-session map me hai — purana session chhoda
        // toh uska counter wahi rukta hai; naya session shuru se ginta hai.
    }

    /**
     * System prompt ke volatile hisse ke tukde — kram: guidance
     * pehle, phir memory block, phir user block (jo chalu aur
     * ghair-khaali hon). Khaali list mile toh prompt me kuch
     * nahi judta.
     */
    fun buildSystemPromptParts(): List<String> {
        val parts = mutableListOf<String>()
        val guidance = MemoryGuidance.buildMemoryGuidance(
            memoryEnabled = store.memoryEnabled,
            profileEnabled = store.userProfileEnabled,
            skillManageAvailable = false // skill likhna BAAD ME (Kadam 6)
        )
        if (guidance.isNotBlank()) parts += guidance
        if (store.memoryEnabled) {
            store.formatForSystemPrompt(MemoryTarget.MEMORY)?.let { parts += it }
        }
        if (store.userProfileEnabled) {
            store.formatForSystemPrompt(MemoryTarget.USER)?.let { parts += it }
        }
        return parts
    }

    fun memoryStore(): MemoryStore = store

    // ------------------------------------------------------------------
    // Nudge — har 10 user turns par model ko yaad dilao ki yaad
    // bachane layak kuch ho toh memory tool se bachaye.
    // Asal: turn_context.py `_tick_memory_nudge` (interval 10,
    // config `memory.nudge_interval`); nudge ka review-prompt
    // background_review.py:376 ke andaaz me.
    // ------------------------------------------------------------------

    private val turnsSinceMemory = mutableMapOf<String, Int>()

    companion object {
        const val NUDGE_INTERVAL = 10

        /** Nudge ka text — foreground turn me system prompt me judta hai. */
        const val NUDGE_TEXT =
            "Consider whether anything from this conversation is worth saving to persistent memory " +
                "(a durable fact about the user, an environment fact, or a standing convention) — " +
                "if so, use the memory tool to save it; otherwise continue normally."
    }
}
