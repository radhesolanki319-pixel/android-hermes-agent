package com.hermes.agent.onboarding

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Pehli-chhoon (first-touch) onboarding hints aur unki
 * dikhai/gayab yaadein — PARITY_LIST §6 (setup/tour/tip line).
 *
 * Asal roop: `agent/onboarding.py` — har hint install par sirf
 * EK baar dikhta hai, pehli baar jab user us vyavhaar-modd par
 * pahunchta hai; yaad `config.yaml` ke `onboarding.seen.<flag>`
 * me rehti hai. Android roop me wahi yaad app ke HermesConfig
 * (SharedPreferences wala config tree) ke `onboarding.seen`
 * hisse me rehti hai — [OnboardingSeenStore] seam ke peeche,
 * taaki jaanch me nakli (fake) store chal sake.
 *
 * Pakke niyam (asal jaise):
 * - Flag naam config keys hain — kabhi badalte nahi.
 * - `markSeen` best-effort hai: galti par false, crash kabhi
 *   nahi (asal `mark_seen` bhi aisa hi hai).
 * - Pehle-sandesh wali note (first-contact) asal task ko kabhi
 *   nahi dabati — TASK_FIRST_CLAUSE har note me sabse pehle hai.
 */

/** Flag: busy-input hint dikh chuka (asal BUSY_INPUT_FLAG). */
const val BUSY_INPUT_FLAG: String = "busy_input_prompt"

/** Flag: tool-progress hint dikh chuka (asal TOOL_PROGRESS_FLAG). */
const val TOOL_PROGRESS_FLAG: String = "tool_progress_prompt"

/** Flag: OpenClaw residue hint dikh chuka (asal OPENCLAW_RESIDUE_FLAG). */
const val OPENCLAW_RESIDUE_FLAG: String = "openclaw_residue_cleanup"

/** Flag: profile-build / setup offer diya ja chuka (asal PROFILE_BUILD_FLAG). */
const val PROFILE_BUILD_FLAG: String = "profile_build_offered"

/**
 * Flag: returning user ka intro latch (asal setup_profile ka
 * RETURNING_USER_FLAG) — purani install par setup intro "seen"
 * maan lene ka nishan.
 */
const val SETUP_INTRO_FLAG: String = "setup_intro"

/**
 * `onboarding.seen` ki yaad ka seam. Production me
 * ConfigOnboardingSeenStore (HermesConfig ke upar); jaanch me
 * nakli store.
 */
interface OnboardingSeenStore {
    /** Is flag wala hint pehle dikh chuka hai? (asal `is_seen`) */
    fun isSeen(flag: String): Boolean

    /**
     * Flag ko seen likho (asal `mark_seen`).
     * @return likha gaya ya pehle se tha — true; galti par false.
     */
    fun markSeen(flag: String): Boolean
}

/**
 * Asal `profile_build_mode`: `onboarding.profile_build` sirf
 * "off" (chhota/bada akshar, kinare ki jagah — sab chalega) par
 * "off", warna "ask". Sirf offer bane ya na bane — yahi tay
 * karta hai.
 */
fun profileBuildMode(config: JsonObject): String {
    val onboarding = config["onboarding"] as? JsonObject ?: return "ask"
    val mode = (onboarding["profile_build"] as? JsonPrimitive)?.contentOrNull
    return if (mode != null && mode.trim().lowercase() == "off") "off" else "ask"
}

/**
 * Asal `setup_command`: platform par /initiate-setup kaise
 * likha jata hai (Telegram ke commands me hyphen nahi chalta;
 * Slack par /hermes ke peeche aata hai).
 */
fun setupCommand(platform: String): String = when (platform) {
    "telegram" -> "/initiate_setup"
    "slack" -> "/hermes initiate-setup"
    else -> "/initiate-setup"
}

// ------------------------------------------------------------------
// Hint ke asal shabd (hu-ba-hu; gateway = markdown wala roop,
// cli = saada text wala roop — Android chat gateway wali shakal
// istemal karti hai, cli wala roop doosre surfaces ke liye hai)
// ------------------------------------------------------------------

private val BUSY_INPUT_HINTS_GATEWAY: Map<String, String> = mapOf(
    "queue" to "💡 First-time tip — I queued your message instead of interrupting. Send `/busy interrupt` to make new messages stop the current task immediately, or `/busy status` to check. This notice won't appear again.",
    "steer" to "💡 First-time tip — I steered your message into the current run; it will arrive after the next tool call instead of interrupting. Send `/busy interrupt` or `/busy queue` to change this, or `/busy status` to check. This notice won't appear again.",
    "redirect" to "💡 First-time tip — I redirected the current run using your message. Completed work stays in context, and `/stop` still cancels the task. Send `/busy queue` to wait for a separate turn, or `/busy status` to check. This notice won't appear again."
)

private const val BUSY_INPUT_HINT_GATEWAY_DEFAULT: String =
    "💡 First-time tip — I just interrupted my current task to answer you. Send `/busy queue` to queue follow-ups for after the current task instead, `/busy steer` to inject them mid-run without interrupting, or `/busy status` to check. This notice won't appear again."

private val BUSY_INPUT_HINTS_CLI: Map<String, String> = mapOf(
    "queue" to "(tip) Your message was queued for the next turn. Use /busy interrupt to make Enter stop the current run instead, or /busy steer to inject mid-run. This tip only shows once.",
    "steer" to "(tip) Your message was steered into the current run; it arrives after the next tool call. Use /busy interrupt or /busy queue to change this. This tip only shows once.",
    "redirect" to "(tip) Your correction redirected the current run without discarding completed work. Use /stop to cancel or /busy queue to wait for a separate turn. This tip only shows once."
)

private const val BUSY_INPUT_HINT_CLI_DEFAULT: String =
    "(tip) Your message interrupted the current run. Use /busy queue to queue messages for the next turn instead, or /busy steer to inject mid-run. This tip only shows once."

/** Pehli baar busy samay sandesh bhejne par dikhne wala hint (gateway roop). */
fun busyInputHintGateway(mode: String): String =
    BUSY_INPUT_HINTS_GATEWAY[mode] ?: BUSY_INPUT_HINT_GATEWAY_DEFAULT

/** Pehli baar busy samay sandesh bhejne par dikhne wala hint (CLI roop). */
fun busyInputHintCli(mode: String): String =
    BUSY_INPUT_HINTS_CLI[mode] ?: BUSY_INPUT_HINT_CLI_DEFAULT

/** Pehla lamba tool chalne par dikhne wala hint (gateway roop). */
fun toolProgressHintGateway(): String =
    "💡 First-time tip — that tool took a while and I'm streaming every step. If the progress messages feel noisy, send `/verbose` to cycle modes (all → new → off). This notice won't appear again."

/** Pehla lamba tool chalne par dikhne wala hint (CLI roop). */
fun toolProgressHintCli(): String =
    "(tip) That tool ran for a while. Use /verbose to cycle tool-progress display modes (all -> new -> off -> verbose). This tip only shows once."

/** Purani OpenClaw directory milne par pehli baar dikhne wala banner (CLI roop). */
fun openclawResidueHintCli(): String =
    "A legacy OpenClaw directory was detected at ~/.openclaw/.\n" +
        "To port your config, memory, and skills over to Hermes, run `hermes claw migrate`.\n" +
        "If you've already migrated and want to archive the old directory, run `hermes claw cleanup` " +
        "(renames it to ~/.openclaw.pre-migration — OpenClaw will stop working after this).\n" +
        "This tip only shows once."

// ------------------------------------------------------------------
// Pehle-sandesh wali notes (asal first_contact_turn_note)
// ------------------------------------------------------------------

/**
 * Dono pehli-note me sajha hissa: asal sandesh/task hamesha
 * pehle, note uske baad (asal TASK_FIRST_CLAUSE, hu-ba-hu).
 */
const val TASK_FIRST_CLAUSE: String =
    "If this message is itself a real request or task, DO THE TASK FIRST -- call " +
        "whatever tools it needs -- and only then, in the closing sentences of that same " +
        "reply, do what this note asks. Never let this note replace or skip work the user " +
        "actually asked for. "

/** Saada pehchan note (asal PLAIN_INTRO_NOTE, hu-ba-hu). */
const val PLAIN_INTRO_NOTE: String =
    "[System note: This is the user's very first message ever. " +
        TASK_FIRST_CLAUSE +
        "What this note asks: briefly introduce yourself and mention that /help shows " +
        "available commands, in one or two sentences.]"

/**
 * Setup offer wali note (asal SETUP_OFFER_NOTE) — `{command}`
 * ki jagah platform ka setup command aata hai.
 */
const val SETUP_OFFER_NOTE_TEMPLATE: String =
    "[System note: This is the user's very first message ever. " +
        TASK_FIRST_CLAUSE +
        "What this note asks: briefly introduce yourself, mention that /help shows available " +
        "commands, and end with this one line: \"I can run a quick setup so I can help you better. " +
        "Send {command} when you want it.\"]"

/** Setup offer note, command bhara hua. */
fun setupOfferNote(command: String): String =
    SETUP_OFFER_NOTE_TEMPLATE.replace("{command}", command)

/**
 * Asal `profile_build_directive` — bina setup-flow wale
 * surfaces par pehle sandesh ke saath judne wali hidayat
 * (hu-ba-hu).
 */
fun profileBuildDirective(): String =
    "\n\n" +
        "[System note: This is the user's very first message ever. " + TASK_FIRST_CLAUSE +
        "What this note asks: after a one-sentence introduction (mention /help " +
        "shows commands), OFFER — do not assume — to build a short profile of them so you can be more useful, and " +
        "explain they can decline or do it later. If and ONLY IF they accept:\n" +
        "  1. Ask for whatever they're comfortable sharing (name, what they do, how they like you to work). " +
        "Volunteered facts come first.\n" +
        "  2. Before ANY external lookup, say what you intend to look up and get explicit consent for that step. Never " +
        "read their connected accounts (email, calendar, etc.) silently — ask each time.\n" +
        "  3. With consent, you may use web_search to confirm public details (e.g. employer, public profiles) from the " +
        "data points they gave.\n" +
        "  4. Save each confirmed, durable fact with the memory tool using target=\"user\" — keep entries compact and " +
        "high-signal.\n" +
        "If they decline at any point, stop immediately and continue normally. Keep the whole exchange light and " +
        "conversational, not an interrogation.]"

/**
 * Asal `first_contact_turn_note` ka Android roop: install ke
 * sabse pehle sandesh ke saath judne wali ek-baar ki note, ya
 * null jab yeh pehla sampark hi nahi hai.
 *
 * - Session history khaali na ho, install par purane sessions
 *   hon, ya sandesh khud setup header se shuru ho — note nahi.
 * - Setup se handoff hokar aayi chat (start_chat wali) aur
 *   setup profile ki apni chat — note nahi (waha setup pehle
 *   hi ho chuka / chal raha hai).
 * - `profile_build` "ask" ho aur offer pehle na diya gaya ho:
 *   offer latch hota hai (PROFILE_BUILD_FLAG seen), phir
 *   guest setup uplabdh ho toh setup-offer note, warna
 *   profile-build directive.
 * - Baaki haalat me saada pehchan note. Andar ki koi galti ho
 *   toh bhi saada note hi milta hai (asal bhi aisa hi hai).
 *
 * @param config merged config ki nakal (profile_build_mode ke liye)
 * @param guestEnabled setup flow is install par uplabdh hai ya nahi
 *   (asal `guest_enabled()` — Nous guest onboarding ka darwaza)
 */
fun firstContactTurnNote(
    config: JsonObject,
    seenStore: OnboardingSeenStore,
    sessionHistoryEmpty: Boolean,
    installHasPriorSessions: Boolean,
    message: String,
    command: String = "/initiate-setup",
    setupHandoff: Boolean = false,
    isSetupProfileHome: Boolean = false,
    guestEnabled: () -> Boolean
): String? {
    if (!sessionHistoryEmpty || installHasPriorSessions || message.startsWith(SETUP_HEADER)) {
        return null
    }
    // Handoff wali task chat user ki apni profile ki pehli chat
    // hoti hai; setup waha pehle hi ho chuka hota hai.
    if (setupHandoff) return null
    // Setup chat apni welcome khud kholti hai.
    if (isSetupProfileHome) return null
    return try {
        if (profileBuildMode(config) == "ask" && !seenStore.isSeen(PROFILE_BUILD_FLAG)) {
            seenStore.markSeen(PROFILE_BUILD_FLAG)
            // /initiate-setup offer sirf wahi jaha setup flow
            // uplabdh hai; warna memory-profile wala offer.
            if (guestEnabled()) setupOfferNote(command) else profileBuildDirective().trim()
        } else {
            PLAIN_INTRO_NOTE
        }
    } catch (e: Exception) {
        PLAIN_INTRO_NOTE
    }
}
