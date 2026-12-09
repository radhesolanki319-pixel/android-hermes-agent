package com.hermes.agent.memory

import com.hermes.agent.providers.ChatMessageDto
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import java.io.File

/**
 * MemoryProvider plugin contract — PARITY_LIST §3.
 *
 * Asal roop: `agent/memory_provider.py` ka `MemoryProvider` ABC —
 * bahari memory providers (holographic, byterover, retaindb jaise
 * `plugins/memory/<naam>/` wale) isi ek darwaze se agent se judte
 * hain. Jeevan-chakkar (asal MemoryManager chalata hai): initialize
 * → system_prompt_block / prefetch / sync_turn har turn → tool
 * dispatch → shutdown, saath me optional `on_*` hooks.
 *
 * Android roop ke farak (jaan-bujh kar, yahi sach hai):
 * - Python ke message dicts ki jagah is app ka wire roop
 *   [ChatMessageDto] hai (role/content/tool_calls wahi).
 * - Tool schemas yaha JSON string ki list hain (app ke
 *   `ToolHandler.schemaJson` wali shakal: {"name", "description",
 *   "parameters"}); [handleToolCall] bhi JSON string hi deta hai.
 * - Python ka contextvars/thread wala hissa (ctx_bound,
 *   spawn_context_thread) yaha nahi hai — Android par provider
 *   ka background kaam uske apne coroutine scope ka hai; manager
 *   sirf fail-open fan-out karta hai (ek provider ki gadbad dusre
 *   ko ya turn ko kabhi nahi rokti).
 * - `initialize` suspend hai (store load IO hai); baaki core
 *   tariqe jaan-bujh kar non-suspend hain — khaas taur par
 *   [systemPromptBlock] aur [prefetch], kyunki prompt banana
 *   non-suspend raaste par hota hai aur asal niyam bhi yahi hai:
 *   prefetch tez ho, recall background me karke cache se do.
 */

/** on_pre_compress checkpoint API ka taaza sanskaran (asal PRE_COMPRESS_CHECKPOINT_API_VERSION). */
const val PRE_COMPRESS_CHECKPOINT_API_VERSION: Int = 2

/** Recall nishan ka default chinh (asal INDICATOR_GLYPH). */
const val MEMORY_INDICATOR_GLYPH: String = "🧠"

/**
 * `memory.provider` ki woh values jinka matlab hai "built-in store,
 * koi bahari plugin nahi" (asal CORE_MEMORY_PROVIDER_SENTINELS).
 * Built-in store core hai: resolution use plugin ki tarah kabhi
 * nahi dhoondhta.
 */
val CORE_MEMORY_PROVIDER_SENTINELS: Set<String> =
    setOf("", "default", "builtin", "built-in", "none")

/** True jab chuna hua naam built-in store ko hi kehta hai. */
fun isCoreMemoryProvider(name: String?): Boolean =
    (name ?: "").trim().lowercase() in CORE_MEMORY_PROVIDER_SENTINELS

/**
 * Pichhli prefetch ne kya ghusaya — pakke recall nishan ke liye
 * (asal `RecallStatus`; manager ka describeRecall ise padhta hai).
 * `count == 0` ka matlab: content aaya par ginati wala nahi
 * (jaise synthesized jawab) — aam taur par dikhta hai.
 */
data class RecallStatus(
    val providerLabel: String,
    val count: Int,
    val glyph: String = MEMORY_INDICATOR_GLYPH
)

/**
 * initialize() ka saaman — asal kwargs ka Android roop.
 * `hermesHome` profile-scoped storage hai (app ka filesDir);
 * koi provider asal `~/.hermes` jaisa path khud na banaye.
 * `agentContext`: "primary" | "subagent" | "cron" | "flush" —
 * primary na ho toh likhai chhod dena asal salah hai.
 */
data class MemoryProviderInit(
    val hermesHome: File,
    val platform: String,
    val agentContext: String = "primary",
    val agentIdentity: String? = null,
    val agentWorkspace: String? = null,
    val parentSessionId: String? = null,
    val userId: String? = null,
    val userIdAlt: String? = null
)

/** Turn ke user-hisse ka lekhak (asal turn_author dict ka roop). */
data class MemoryTurnAuthor(
    val id: String? = null,
    val name: String? = null,
    val isBot: Boolean = false
)

/** onTurnStart ke saath ka per-turn saaman (asal kwargs ka roop). */
data class MemoryTurnInfo(
    val remainingTokens: Int? = null,
    val model: String? = null,
    val platform: String? = null,
    val toolCount: Int? = null,
    val author: MemoryTurnAuthor? = null
)

/**
 * Setup field — asal `get_config_schema()` ke dict ka roop:
 * `key`, `description`, `secret` (raaz — keystore/.env taraf),
 * `required`, `default`, `choices`, `type` (text | integer |
 * number | boolean), `minimum`/`maximum`/`step`, `url`, `envVar`.
 */
data class MemoryProviderConfigField(
    val key: String,
    val description: String = "",
    val secret: Boolean = false,
    val required: Boolean = false,
    val default: String? = null,
    val choices: List<String> = emptyList(),
    val type: String = "text",
    val minimum: Double? = null,
    val maximum: Double? = null,
    val step: Double? = null,
    val url: String? = null,
    val envVar: String? = null
)

/**
 * Bahari memory provider ka contract — asal `MemoryProvider` ABC
 * ka hu-ba-hu Kotlin roop. Core tariqe (name / isAvailable /
 * initialize / getToolSchemas) har provider ko dene hain; baaki
 * sab ke default roop asal jaise khaali/no-op hain — jo hook
 * chahiye wahi override karo.
 */
interface MemoryProvider {

    /** Chhota pehchan naam (jaise 'builtin', 'holographic'). */
    val name: String

    /**
     * Jo provider har safal onPreCompress par durable checkpoint
     * rakhta hai woh ise [PRE_COMPRESS_CHECKPOINT_API_VERSION]
     * (2) kare; 1 = purana best-effort roop.
     */
    val preCompressCheckpointApiVersion: Int
        get() = 1

    // -- Core lifecycle (yeh dene hi hain) ---------------------------

    /**
     * Configured, credentialed aur taiyaar hai? Activation ka
     * darwaza; sirf config/deps jaancho, network NAHI.
     */
    fun isAvailable(): Boolean

    /**
     * Agent shuru hone par ek baar (connections, resources).
     * [init] me hamesha hermesHome + platform hota hai.
     */
    suspend fun initialize(sessionId: String, init: MemoryProviderInit)

    /** Is provider ke tool schemas (JSON strings); na hon toh khaali. */
    fun getToolSchemas(): List<String>

    // -- Core lifecycle (default roop asal jaise) --------------------

    /** "Provider unavailable" chetaavni ke liye user-facing wajah. */
    fun unavailableReason(): String = ""

    /**
     * STATIC system-prompt text; "" toh chhodo. Recall wala
     * context yaha NAHI — woh [prefetch] se aata hai.
     */
    fun systemPromptBlock(): String = ""

    /**
     * Aane wale turn ke liye recall context ("" toh kuch nahi).
     * Tez hona chahiye — recall background me karke cache se do;
     * `sessionId` saath-saath chalte sessions ko alag rakhta hai.
     */
    fun prefetch(query: String, sessionId: String = ""): String = ""

    /** Har turn ke baad background recall queue karo; [prefetch] agle turn use khata hai. */
    fun queuePrefetch(query: String, sessionId: String = "") {}

    /**
     * Aakhri [prefetch] ne kya ghusaya (null = koi nishan nahi).
     * Sirf AAKHRI prefetch ka haal ho — purani ginati kabhi nahi.
     */
    fun recallStatus(): RecallStatus? = null

    /**
     * Poora hua turn persist karo (non-blocking rakho).
     * `messages` ab tak ki baat-cheet ka wire roop hai;
     * `turnAuthor` user-hisse ka lekhak (ho toh).
     */
    fun syncTurn(
        userContent: String,
        assistantContent: String,
        sessionId: String = "",
        messages: List<ChatMessageDto>? = null,
        turnAuthor: MemoryTurnAuthor? = null
    ) {
    }

    /**
     * Is provider ke kisi tool ki call sambhalo; JSON string
     * wapas dena hai. Default asal jaisa hai: jo tool provider
     * nahi sambhalta, uspar saaf galti.
     */
    suspend fun handleToolCall(toolName: String, argsJson: String): String {
        throw UnsupportedOperationException("Provider $name does not handle tool $toolName")
    }

    /** Saaf band — queues flush, connections band. */
    fun shutdown() {}

    // -- Optional hooks (jo chahiye wahi override karo) --------------

    /** Per-turn tick; [info] me is turn ka saaman (model, author aadi). */
    fun onTurnStart(turnNumber: Int, message: String, info: MemoryTurnInfo = MemoryTurnInfo()) {}

    /**
     * Pehchan-mapping values jo badle toh cached gateway agent
     * bust hona chahiye. Provider-namespaced keys, JSON values.
     * Bina initialize hue bhi bulaya ja sakta hai — sasta aur
     * read-only rakho.
     */
    fun identitySignature(): JsonObject = buildJsonObject { }

    /** Session ke asal ant par extraction; per-turn kabhi nahi. */
    fun onSessionEnd(messages: List<ChatMessageDto>) {}

    /**
     * Session id beech me badla (resume/branch/reset/compression)
     * bina teardown ke: per-session haalat naye id se bandho.
     * `reset` sirf asal nayi baat-cheet par true; `rewound`:
     * wahi id, par transcript kata hua.
     */
    fun onSessionSwitch(
        newSessionId: String,
        parentSessionId: String = "",
        reset: Boolean = false,
        rewound: Boolean = false
    ) {
    }

    /** Compress hone ja rahe messages se khaas baatein — summary prompt me jati hain. */
    fun onPreCompress(messages: List<ChatMessageDto>): String = ""

    /** Parent taraf se poori delegation ka mushahida (subagent ka apna provider session nahi hota). */
    fun onDelegation(task: String, result: String, childSessionId: String = "") {}

    /** Setup fields ([] toh koi nahi) — [MemoryProviderConfigField] dekho. */
    fun getConfigSchema(): List<MemoryProviderConfigField> = emptyList()

    /**
     * Non-secret setup values provider ki apni config me likho.
     * Plugin ko ya toh ise override karna hai ya sirf env-var
     * wale fields (har field par `envVar`) istemal karne hain.
     */
    fun saveConfig(values: Map<String, String>, hermesHome: File) {}

    /**
     * Built-in memory-tool likhai ka aaina (`action`: add |
     * replace | remove; `target`: memory | user). Replace/remove
     * par metadata["previous_content"] native-store lock ke andar
     * chuni gayi poori purani entry hoti hai. Khabar safal poori
     * likhai (ya batch) ke baad jati hai; batch ka har operation
     * pichhle operation ke natije ko dekhta hai.
     */
    fun onMemoryWrite(
        action: String,
        target: String,
        content: String,
        metadata: Map<String, String> = emptyMap()
    ) {
    }

    /**
     * Provider state ke woh paths jo hermes home ke BAHAR hain
     * (backup/import ke liye). Bina initialize() aur bina
     * network ke chalna chahiye.
     */
    fun backupPaths(): List<String> = emptyList()
}

/**
 * Bina semantic signal wale prompts — asal TRIVIAL_PROMPT_RE.
 * Anchored hai aur peeche sirf whitespace/punctuation hai,
 * isliye "k8s"/"yolo"/"note" match NAHI hote par "hi!"/
 * "thanks :)"/"done???" hote hain.
 */
val TRIVIAL_PROMPT_RE: Regex = Regex(
    "^(yes|no|ok|okay|sure|thanks|thank you|y|n|yep|nope|yeah|nah|" +
        "hi|hey|hello|yo|sup|" +
        "continue|go ahead|do it|proceed|got it|cool|nice|great|done|next|lgtm|k)" +
        "[\\s!?.:;,\"'~\\u2018\\u2019\\u201C\\u201D\\u2014\\u2013\\u2026()\\[\\]{}<>*&^%\\$#@!+=`\\u00A0]*$",
    RegexOption.IGNORE_CASE
)

/**
 * True khaali input, slash commands aur bare greetings/
 * acknowledgements par (recall chhodne se ek round-trip bachta
 * hai aur purana context ek-shabd wale jawab ko nahi bhatkata).
 */
fun isTrivialPrompt(text: String?): Boolean {
    val stripped = (text ?: "").trim()
    if (stripped.isEmpty() || stripped.startsWith("/")) return true
    return TRIVIAL_PROMPT_RE.matchEntire(stripped) != null
}
