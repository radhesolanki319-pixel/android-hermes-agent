package com.hermes.agent.memory

import android.util.Log
import com.hermes.agent.agent.ResolvedCall
import com.hermes.agent.providers.ChatMessageDto
import kotlinx.coroutines.CancellationException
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
 * Bahari memory providers (§3 MemoryProvider contract):
 * [BuiltinMemoryProvider] store ko hi contract ke peeche rakhta
 * hai — woh hamesha pehla provider hai. Config se chuna hua EK
 * bahari provider ([MemoryProviderRegistry] se resolution,
 * `memory.provider` wala asal niyam) uske SAATH jud sakta hai;
 * manager ke saare fan-out (prompt block, turn hooks, sync,
 * memory-write mirror) fail-open hain — ek provider ki gadbad
 * turn ko kabhi nahi rokti. Koi bahari provider na ho (aaj ki
 * asal haalat) toh vyavhaar aaj jaisa hi hai, kyunki prompt
 * blocks bhi ab builtin provider ke systemPromptBlock se hi
 * aate hain — wahi snapshot, wahi kram, wahi jod.
 */
class MemoryManager(
    private val store: MemoryStore,
    private val providerRegistry: MemoryProviderRegistry? = null,
    private val selectedProviderName: () -> String? = { null },
    private val providerInit: MemoryProviderInit? = null,
    private val queryRewriter: MemoryQueryRewriter? = null
) {

    /** Built-in store, contract ke peeche — hamesha pehla provider. */
    val builtinProvider: MemoryProvider = BuiltinMemoryProvider(store)

    private var externalProvider: MemoryProvider? = null
    private var providersResolved = false
    private var providersInitialized = false
    private val sessionTurnCounts = mutableMapOf<String, Int>()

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
        // §3 contract: providers ko initialize (pehli baar) +
        // onTurnStart tick — fail-open, nudge ke hisaab se alag.
        initializeProviders(sessionId)
        val turnNumber = (sessionTurnCounts[sessionId] ?: 0) + 1
        sessionTurnCounts[sessionId] = turnNumber
        // §3 egress redaction (asal on_turn_start): provider ki taraf
        // jaane wala message pehle scrub hota hai. Yaha message abhi
        // khaali jata hai (beginTurn ke paas user text nahi hai),
        // par seema wahi rakhi hai jaha asal use rakhta hai.
        val turnMessage = EgressRedaction.redactForProvider("")
        fanOut("onTurnStart") { it.onTurnStart(turnNumber, turnMessage) }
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
     * (Turn ki jodi ka provider-sync [syncTurn] se hota hai —
     * use content chahiye, isliye woh alag bulaya jata hai.)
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
     * pehle, phir har provider ka system_prompt_block (built-in
     * pehle, bahari baad me — asal `build_system_prompt` ka
     * kram). Khaali list mile toh prompt me kuch nahi judta.
     * Built-in ke block me wahi memory/user snapshot hai jo pehle
     * seedha store se aata tha — antim prompt badla nahi hai.
     */
    fun buildSystemPromptParts(): List<String> {
        val parts = mutableListOf<String>()
        val guidance = MemoryGuidance.buildMemoryGuidance(
            memoryEnabled = store.memoryEnabled,
            profileEnabled = store.userProfileEnabled,
            skillManageAvailable = false // skill likhna BAAD ME (Kadam 6)
        )
        if (guidance.isNotBlank()) parts += guidance
        for (provider in activeProviders()) {
            val block = try {
                provider.systemPromptBlock()
            } catch (e: Exception) {
                Log.d(TAG, "Memory provider '${provider.name}' systemPromptBlock fail: ${e.message}")
                ""
            }
            if (block.isNotBlank()) parts += block
        }
        return parts
    }

    fun memoryStore(): MemoryStore = store

    // ------------------------------------------------------------------
    // §3 MemoryProvider contract — registry resolution + fail-open
    // fan-out (asal memory_manager.py ka _each_provider niyam:
    // ek provider ki gadbad dusre ko ya turn ko kabhi nahi rokti).
    // ------------------------------------------------------------------

    /** Sakriya providers — built-in hamesha pehle, bahari ho toh uske baad. */
    fun providers(): List<MemoryProvider> = activeProviders()

    private fun activeProviders(): List<MemoryProvider> {
        ensureResolved()
        val external = externalProvider
        return if (external == null) listOf(builtinProvider) else listOf(builtinProvider, external)
    }

    /**
     * Chuna hua bahari provider ek baar resolve karo (lazy —
     * pehle turn tak plugin load poora ho chuka hota hai).
     * Resolution kabhi fail nahi karta: gadbad = built-in only.
     */
    private fun ensureResolved() {
        if (providersResolved) return
        providersResolved = true
        externalProvider = try {
            providerRegistry?.resolveExternal(selectedProviderName())
        } catch (e: Exception) {
            Log.d(TAG, "Memory provider resolution fail: ${e.message}")
            null
        }
    }

    /** Providers ko ek baar initialize karo (init saaman ho tabhi). */
    private suspend fun initializeProviders(sessionId: String) {
        if (providersInitialized) return
        val init = providerInit ?: return
        providersInitialized = true
        for (provider in activeProviders()) {
            try {
                provider.initialize(sessionId, init)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Memory provider '${provider.name}' initialize fail: ${e.message}")
            }
        }
    }

    /** Har provider par call chalao — galti nigal kar aage badho. */
    private fun fanOut(label: String, call: (MemoryProvider) -> Unit) {
        for (provider in activeProviders()) {
            try {
                call(provider)
            } catch (e: Exception) {
                Log.d(TAG, "Memory provider '${provider.name}' $label fail: ${e.message}")
            }
        }
    }

    /**
     * Recall query taiyaar karo — §3 query rewrite ki seema
     * (asal `plugins/memory/query_rewrite.py` ka
     * `rewrite_memory_query`, jo koi bhi provider apna query
     * rewriter bana sakta hai).
     *
     * Rewriter wired ho aur session call mile toh aakhri
     * user message pehle ek saaf retrieval sawal me badalta
     * hai ([MemoryQueryRewriter]); rewrite na bane (fail /
     * nakara / koi route nahi) toh kachcha message hi query
     * rehta hai — asal "" = purana vyavhaar wala niyam.
     * Rewriter hi na ho toh message jaisa hai waisa.
     *
     * Note: yeh seema sirf query BADALTI hai. Provider ki
     * taraf jaane se pehle ki egress safai ([EgressRedaction])
     * isse alag kadam hai — asal me bhi manager query ko
     * pehle redact karke provider ko deta hai aur rewrite
     * provider ke andar hota hai; yaha rewrite seema par hai
     * isliye bulane wala fan-out pehle redact, phir yeh,
     * phir provider — kram asal jaisa hi banta hai.
     */
    suspend fun prepareRetrievalQuery(userMessage: String, sessionCall: ResolvedCall?): String {
        val rewriter = queryRewriter ?: return userMessage
        if (sessionCall == null) return userMessage
        return rewriter.rewriteOrOriginal(userMessage, sessionCall)
    }

    /**
     * Turn ki jodi providers ko sync karo (asal `sync_all`).
     * Built-in ke liye no-op hai (likhai pehle hi persist hai);
     * bahari provider apna turn yaha save karta hai. Fail-open.
     *
     * §3 egress redaction (asal `sync_all` ki `_redact_for_provider`
     * call): user + assistant + transcript slice pehle [EgressRedaction]
     * se scrub hote hain — providers jo milta hai use archive karte
     * hain, isliye raaz kabhi kachcha bahar nahi jata. Built-in ki
     * LOCAL haalat isse nahi badalti (uska syncTurn no-op hai aur
     * store ki likhai memory tool se seedhi hoti hai, bina scrub ke —
     * asal jaisa).
     */
    fun syncTurn(
        sessionId: String,
        userContent: String,
        assistantContent: String,
        messages: List<ChatMessageDto>? = null
    ) {
        val (cleanUser, cleanAssistant, cleanMessages) =
            EgressRedaction.redactTurnForEgress(userContent, assistantContent, messages)
        fanOut("syncTurn") { it.syncTurn(cleanUser, cleanAssistant, sessionId, cleanMessages) }
    }

    /**
     * Safal memory-tool likhai ka aaina bahari provider ko
     * (asal `on_memory_write` — mirror sirf external ko jata
     * hai; built-in khud store hai). Fail-open.
     */
    fun notifyMemoryWrite(
        action: String,
        target: MemoryTarget,
        content: String,
        previousContent: String? = null
    ) {
        ensureResolved()
        val external = externalProvider ?: return
        val metadata = mutableMapOf<String, String>()
        metadata["tool_name"] = "memory"
        if (previousContent != null) metadata["previous_content"] = previousContent
        // §3 egress redaction (asal `on_memory_write`): mirror sirf
        // bahari provider ko jata hai aur content + metadata pehle
        // scrub hote hain. Local store ki asal likhai (MemoryTool)
        // isse nahi guzarti — asal jaisa.
        val (cleanContent, cleanMetadata) =
            EgressRedaction.redactContentAndMetadata(content, metadata)
        try {
            external.onMemoryWrite(action, target.name.lowercase(), cleanContent, cleanMetadata)
        } catch (e: Exception) {
            Log.d(TAG, "Memory provider '${external.name}' onMemoryWrite fail: ${e.message}")
        }
    }

    /**
     * Pakka recall nishan (asal `describe_recall`) — aakhri
     * prefetch ne kya ghusaya, provider-war jod kar. Kuch na
     * ghusa ho toh khaali.
     */
    fun describeRecall(): String {
        val segments = mutableListOf<String>()
        for (provider in activeProviders()) {
            val status = try {
                provider.recallStatus()
            } catch (e: Exception) {
                null
            } ?: continue
            val detail = when {
                status.count == 1 -> "recalled 1 memory"
                status.count > 1 -> "recalled ${status.count} memories"
                else -> "recalled relevant memory"
            }
            segments += "${status.glyph} ${status.providerLabel} — $detail"
        }
        return segments.joinToString("  ")
    }

    /** Saare providers ko saaf band karo (asal `shutdown_all`). */
    fun shutdownProviders() {
        fanOut("shutdown") { it.shutdown() }
    }

    // ------------------------------------------------------------------
    // Nudge — har 10 user turns par model ko yaad dilao ki yaad
    // bachane layak kuch ho toh memory tool se bachaye.
    // Asal: turn_context.py `_tick_memory_nudge` (interval 10,
    // config `memory.nudge_interval`); nudge ka review-prompt
    // background_review.py:376 ke andaaz me.
    // ------------------------------------------------------------------

    private val turnsSinceMemory = mutableMapOf<String, Int>()

    companion object {
        private const val TAG = "MemoryManager"

        const val NUDGE_INTERVAL = 10

        /** Nudge ka text — foreground turn me system prompt me judta hai. */
        const val NUDGE_TEXT =
            "Consider whether anything from this conversation is worth saving to persistent memory " +
                "(a durable fact about the user, an environment fact, or a standing convention) — " +
                "if so, use the memory tool to save it; otherwise continue normally."
    }
}
