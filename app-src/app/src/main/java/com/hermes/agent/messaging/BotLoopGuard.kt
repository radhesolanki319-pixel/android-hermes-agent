package com.hermes.agent.messaging

// Bot loop guard — asal `gateway/bot_loop_guard.py` ka Android roop.
//
// `{PLATFORM}_ALLOW_BOTS` sirf admission tay karta hai, isliye do
// Hermes profile ek doosre ko jawab dete hue kabhi rukte nahi. Guard
// prati conversation (profile, platform, chat) ek sliding-window
// budget ginta hai: window me `max_events` bot message aa jayein toh
// `cooldown_seconds` tak aage wale bot message drop hote hain.
//
// Settings har call par dobara padhi jati hain (asal jaisa) —
// config.yaml edit bina restart ke lagu ho jata hai. Clock
// monotonic hai (asal `time.monotonic`); test ke liye inject karo.

/** Asal `BotLoopGuardSettings` — defaults wahi numbers. */
data class BotLoopGuardSettings(
    val enabled: Boolean = true,
    val maxEvents: Int = 20,
    val windowSeconds: Double = 300.0,
    val cooldownSeconds: Double = 600.0
)

private val BOT_LOOP_TRUTHY = setOf("true", "1", "yes", "on")
private val BOT_LOOP_FALSY = setOf("false", "0", "no", "off")

/** Asal `_as_bool` — bool waisa ka waisa, text truthy/falsy, warna default. */
private fun botLoopAsBool(raw: Any?, default: Boolean): Boolean {
    if (raw is Boolean) return raw
    val text = raw?.toString()?.trim()?.lowercase().orEmpty()
    if (text in BOT_LOOP_TRUTHY) return true
    if (text in BOT_LOOP_FALSY) return false
    return default
}

/** Asal `_as_positive` — positive number, warna default. */
private fun botLoopAsPositive(raw: Any?, default: Double): Double {
    if (raw is Boolean) return default
    val value = (raw as? Number)?.toDouble() ?: raw?.toString()?.toDoubleOrNull() ?: return default
    return if (value > 0) value else default
}

/** Asal `_as_positive_int` — positive poora number, warna default. */
private fun botLoopAsPositiveInt(raw: Any?, default: Int): Int {
    val value = botLoopAsPositive(raw, 0.0)
    return if (value >= 1 && value == value.toInt().toDouble()) value.toInt() else default
}

/**
 * Asal `settings_from_config` — `gateway.bot_loop_guard` block se
 * settings banao; kharab value default rehti hai. Block dict na ho
 * toh poora default.
 */
fun botLoopGuardSettingsFromMap(block: Map<String, Any?>?): BotLoopGuardSettings {
    if (block == null) return BotLoopGuardSettings()
    val defaults = BotLoopGuardSettings()
    return BotLoopGuardSettings(
        enabled = botLoopAsBool(block["enabled"], defaults.enabled),
        maxEvents = botLoopAsPositiveInt(block["max_events"], defaults.maxEvents),
        windowSeconds = botLoopAsPositive(block["window_seconds"], defaults.windowSeconds),
        cooldownSeconds = botLoopAsPositive(block["cooldown_seconds"], defaults.cooldownSeconds)
    )
}

/**
 * Bot loop guard ki conversation key — asal
 * `_bot_loop_guard_conversation`: ek budget prati conversation,
 * prati sender pair nahi (warna N bot ko N budget mil jata).
 * `profile` adapter-profile hai (khaali = default).
 */
data class BotLoopConversation(
    val profile: String,
    val platform: String,
    val chatId: String
)

/**
 * Per-conversation sliding window + cooldown — asal `BotLoopGuard`.
 * Thread-safe (`synchronized`, asal ke Lock jaisa).
 *
 * @param settingsProvider settings dene wala (har call par padha
 *   jata hai — config edit bina restart ke lagu).
 * @param clock monotonic seconds dene wala (default nanoTime).
 */
class BotLoopGuard(
    private val settingsProvider: () -> BotLoopGuardSettings = { BotLoopGuardSettings() },
    private val clock: () -> Double = { System.nanoTime() / 1_000_000_000.0 }
) {
    private val lock = Any()
    private val events = mutableMapOf<BotLoopConversation, ArrayDeque<Double>>()
    private val cooldownUntil = mutableMapOf<BotLoopConversation, Double>()
    private var lastSweep = 0.0

    /** Kitni conversations track ho rahi hain (diagnostics). */
    val trackedConversations: Int
        get() = synchronized(lock) { events.size }

    /**
     * Conversation cooling down me hai ya nahi — sirf padhta hai,
     * isliye jitni baar chaho puchho (asal `blocked`).
     */
    fun blocked(conversation: BotLoopConversation): Boolean {
        if (!settingsProvider().enabled) return false
        synchronized(lock) {
            return (cooldownUntil[conversation] ?: 0.0) > clock()
        }
    }

    /**
     * Ek admitted bot message gino — asal `admit`.
     *
     * Wapas `(allowed, state)`; state: `disabled` (guard band),
     * `ok`, `tripped` (is message ne cooldown shuru kiya),
     * `cooldown` (pehle se thanda ho raha hai).
     */
    fun admit(conversation: BotLoopConversation): Pair<Boolean, String> {
        val settings = settingsProvider()
        if (!settings.enabled) return true to "disabled"
        val now = clock()
        synchronized(lock) {
            sweepLocked(now, settings)
            if ((cooldownUntil[conversation] ?: 0.0) > now) return false to "cooldown"
            val queue = events.getOrPut(conversation) { ArrayDeque() }
            val cutoff = now - settings.windowSeconds
            while (queue.isNotEmpty() && queue.first() <= cutoff) queue.removeFirst()
            if (queue.size >= settings.maxEvents) {
                cooldownUntil[conversation] = now + settings.cooldownSeconds
                queue.clear()
                return false to "tripped"
            }
            queue.addLast(now)
            return true to "ok"
        }
    }

    /** Aalsi conversations hatao — zyada se zyada ek window me ek baar. */
    private fun sweepLocked(now: Double, settings: BotLoopGuardSettings) {
        if (now - lastSweep < settings.windowSeconds) return
        lastSweep = now
        val idleCutoff = now - settings.windowSeconds
        val idleKeys = events.filter { (_, q) -> q.isEmpty() || q.last() <= idleCutoff }.keys.toList()
        for (key in idleKeys) events.remove(key)
        val coolKeys = cooldownUntil.filter { (_, until) -> until <= now }.keys.toList()
        for (key in coolKeys) cooldownUntil.remove(key)
    }
}
