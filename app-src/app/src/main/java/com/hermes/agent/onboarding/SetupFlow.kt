package com.hermes.agent.onboarding

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Setup flow ki asal shaklein — PARITY_LIST §6 (setup/tour/tip
 * line). Teen asal jagah se port:
 *
 * - `agent/initiate_setup_prompt.py` — header, app ki opening
 *   (INTRO), naam wale sawal ki pehchan, aur scripted opening
 *   (prelude) jo sirf bina-jawab wale opening card dobara
 *   chalati hai.
 * - `agent/initiate_setup_facts.py` — fork card ki katar
 *   (rows), account ke naam ka sujhaav (suggested name) ke
 *   niyam, aur handoff template ki parsing.
 * - `optional-skills/productivity/initiate-setup/SKILL.md` —
 *   beats ka kram aur har card ki asal shakl (kind, question,
 *   options, multi_select) — neeche ke card builders wahi
 *   Quick Reference wali shaklein hain.
 *
 * Flow ka kram (skill): opening (naam, accent) → connectors →
 * plugins → layout → tour offer → fork → (machine par
 * machine_use) → start_chat se handoff. Card ke jawab ke saath
 * aane wala `next` hi agla card batata hai — woh hissa
 * SetupChooseTool ke engine me hai; yaha sirf cardon ki
 * shaklein aur opening ka scripted hissa hai.
 */

/** Setup turn ki pehchan wala header (asal HEADER). */
const val SETUP_HEADER: String = "[/initiate-setup]"

/** App ki opening line (asal INTRO, hu-ba-hu). */
const val SETUP_INTRO: String =
    "Hi, I'm Hermes.\n\nLet's set things up for you. Then we'll get something cool done."

/** Naam wale card ka sawal (asal NAME_QUESTION, hu-ba-hu). */
const val NAME_QUESTION: String = "What should I call you?"

/** Accent wale card ka sawal (skill ki Quick Reference se). */
const val ACCENT_QUESTION: String = "Which colour?"

/** Theme wale card ka sawal (skill ke failure-handling se). */
const val THEME_QUESTION: String = "Light or dark?"

/** Fork card ka default sawal (asal FORK_QUESTION, hu-ba-hu). */
const val FORK_QUESTION: String = "Know what you'd like it to make?"

// ------------------------------------------------------------------
// Cardon ki shaklein (skill ki Quick Reference — har setup_choose
// call me options hamesha jata hai; app ki soochi ke liye [])
// ------------------------------------------------------------------

/** Ek setup card ki payload shakl: {kind, question, options, multi_select}. */
fun setupCardPayload(
    kind: String,
    question: String,
    options: JsonArray = JsonArray(emptyList()),
    multiSelect: Boolean = false
): JsonObject = buildJsonObject {
    put("kind", kind)
    put("question", question)
    put("options", options)
    put("multi_select", multiSelect)
}

/** Opening ka naam card. (Account naam wali katar setup_choose khud jodta hai.) */
fun nameCard(): JsonObject = setupCardPayload("question", NAME_QUESTION)

/** Opening ka accent card. */
fun accentCard(): JsonObject = setupCardPayload("accent", ACCENT_QUESTION)

/** Beat 1 — apps (connectors) card. */
fun connectorsCard(): JsonObject =
    setupCardPayload("connectors", "Which of these do you use?", multiSelect = true)

/** Beat 2 — plugins card. */
fun pluginsCard(): JsonObject =
    setupCardPayload("plugins", "Want any of these?", multiSelect = true)

/** Beat 3 — layout card. */
fun layoutCard(): JsonObject = setupCardPayload("layout", "Which layout?")

/** Beat 4 — tour offer card. */
fun tourOfferCard(): JsonObject = setupCardPayload("tour", "Want a look around first?")

/** Beat 5 — fork card (sawal tathyon se aata hai; na ho toh FORK_QUESTION). */
fun forkCardPayload(question: String): JsonObject = setupCardPayload("fork", question)

/** Beat 6 — machine_use card (sirf fork par "machine" chunne par). */
fun machineUseCard(machineKind: String): JsonObject =
    setupCardPayload("machine_use", "What's this $machineKind mainly for?")

/** Rah se bhatakne par theme card (skill ke failure-handling se). */
fun themeCard(): JsonObject = setupCardPayload("theme", THEME_QUESTION)

// ------------------------------------------------------------------
// Account naam ka sujhaav (asal _suggested_name)
// ------------------------------------------------------------------

/** Aam system naam jo kisi vyakti ke naam nahi hain (asal _NON_NAMES). */
private val NON_NAMES: Set<String> = setOf(
    "admin", "administrator", "default", "guest", "me", "owner", "root", "test", "user"
)

private val HANDLE_CHARS: Regex = Regex("[\\d_@/\\\\]")

/**
 * Asal `_suggested_name`: sirf asal poora naam banta hai
 * sujhaav; login handle kabhi naam bankar nahi aata. Naam
 * 2–40 akshar, aam system naam nahi, login se alag; ank /
 * underscore / @ wale ya poori-chhoti (all-lowercase) shakl
 * handle mani jati hai. Jagah saaf karke (whitespace dabaa
 * kar) milta hai, ya null.
 */
fun suggestedName(fullName: String, login: String): String? {
    val name = fullName.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    if (name.length !in 2..40) return null
    if (name.lowercase() in NON_NAMES) return null
    if (name.lowercase() == login.lowercase()) return null
    if (HANDLE_CHARS.containsMatchIn(name)) return null
    // Poora chhota (all-lowercase) naam handle lagta hai;
    // bina case wala naam (jaise Cheeni) isse nahi rukta.
    if (name == name.lowercase() && name != name.uppercase()) return null
    return name
}

// ------------------------------------------------------------------
// Fork card ki katar (asal fork_card)
// ------------------------------------------------------------------

/** Roz ke brief ke kaam na aane wale connectors (asal _NOT_BRIEF). */
private val NOT_BRIEF: Set<String> = setOf(
    "discord", "spotify", "steam", "telegram", "whatsapp", "youtube", "twitch", "reddit"
)

private fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject

private fun JsonObject?.stringList(key: String): List<String> {
    val arr = this?.get(key) as? JsonArray ?: return emptyList()
    return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
}

private fun optionRow(id: String, label: String): JsonObject = buildJsonObject {
    put("id", id)
    put("label", label)
}

/** Fork ki sthir katar (asal _fork ki options) — machine kind bhara hua. */
fun forkFixedRows(machineKind: String): List<JsonObject> = listOf(
    optionRow("mind", "I have something in mind"),
    optionRow("machine", "Help me set up this $machineKind"),
    optionRow("figure", "Let's figure it out together")
)

/**
 * Asal `fork_card` ki options: pehle do pehle-kaam (first
 * tasks) — picks aur machine se bane hue — phir sthir katar.
 * Katar banane ka kram asal jaisa: picks ka pehla kaam,
 * machine ka pehla, baaki picks, baaki machine, phir
 * "kuch nahi se" wale kaam; unme se pehle do hi card par
 * aate hain.
 *
 * Plugin wale kaam cards ke `plugin_tasks` se aate hain
 * (tathya wala hissa — wiring bharta hai); yaha sirf unhi ke
 * kaam aate hain jinke plugins user ne plugins card par
 * chune hon.
 */
fun forkOptions(cards: JsonObject): JsonArray {
    val suggest = cards.obj("suggest")
    val kind = (suggest?.get("kind") as? JsonPrimitive)?.contentOrNull ?: "computer"
    val spark = (suggest?.get("spark") as? JsonPrimitive)?.contentOrNull == "true"

    // Picks se bane kaam (asal _from_picks).
    val picks = cards.obj("picks")
    val pickIds = cards.obj("pick_ids")
    val apps = picks.stringList("connectors")
        .filter { it.lowercase() !in NOT_BRIEF }
    val pickedPlugins = pickIds.stringList("plugins").toSet()
    val pickRows = mutableListOf<JsonObject>()
    if (apps.isNotEmpty()) {
        pickRows += optionRow("brief", "A daily brief from ${apps.take(2).joinToString(" and ")}")
    }
    val pluginTasks = cards.obj("plugin_tasks")
    if (pluginTasks != null) {
        for ((taskId, taskEl) in pluginTasks) {
            val task = taskEl as? JsonObject ?: continue
            val taskPlugins = task.stringList("plugins")
            if (taskPlugins.any { it in pickedPlugins }) {
                val label = (task["label"] as? JsonPrimitive)?.contentOrNull ?: continue
                pickRows += optionRow(taskId, label)
            }
        }
    }
    if (apps.isNotEmpty()) {
        pickRows += optionRow("week", "A summary of my week")
    }

    // Machine se bane kaam (asal _from_machine — sirf Spark par).
    val machineRows = if (spark) {
        listOf(optionRow("apps", "Install a few apps for this $kind"))
    } else {
        emptyList()
    }

    // Kuch nahi se bane kaam (asal _from_nothing).
    val nothingRows = listOf(
        optionRow("page", "A one-page guide to this $kind"),
        optionRow("script", "A quick script that tidies my Downloads")
    )

    val ordered = pickRows.take(1) + machineRows.take(1) +
        pickRows.drop(1) + machineRows.drop(1) + nothingRows

    // Sthir katar: cards me rakhi hui fork katar ho toh wahi,
    // warna yahi banti hai (asal _fork).
    val storedFork = cards.obj("fork")
    val storedOptions = storedFork?.get("options") as? JsonArray
    val fixed = storedOptions?.toList() ?: forkFixedRows(kind)

    return buildJsonArray {
        for (row in ordered.take(2)) add(row)
        for (row in fixed) add(row)
    }
}

/** Fork card ka sawal: cards me rakha ho toh wahi, warna FORK_QUESTION. */
fun forkQuestion(cards: JsonObject): String {
    val stored = cards.obj("fork")?.get("question") as? JsonPrimitive
    return stored?.contentOrNull ?: FORK_QUESTION
}

// ------------------------------------------------------------------
// Handoff template (asal _handoff)
// ------------------------------------------------------------------

/** Handoff sandesh ke teen hisse (templates/handoff.md se). */
data class HandoffParts(
    val message: String,
    val build: String,
    val machine: String
)

private val HANDOFF_SECTION: Regex = Regex(
    "^## (\\S+)\n\n(.*?)\n*(?=^## |\\Z)",
    setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL)
)

/**
 * Asal `_handoff`: template ke `## message` / `## build` /
 * `## machine` hisse; machine hisse me <machine_kind> aur
 * <description> ki jagah asal values. Koi hissa na mile toh
 * saaf galti (asal KeyError wali haalat) — aadha handoff
 * kabhi nahi banta.
 */
fun parseHandoffTemplate(templateText: String, machineKind: String, description: String): HandoffParts {
    val sections = mutableMapOf<String, String>()
    for (match in HANDOFF_SECTION.findAll(templateText)) {
        sections[match.groupValues[1]] = match.groupValues[2]
    }
    fun section(name: String): String =
        sections[name] ?: throw IllegalStateException("handoff template is missing section: $name")
    val machine = section("machine")
        .replace("<machine_kind>", machineKind)
        .replace("<description>", description)
    return HandoffParts(message = section("message"), build = section("build"), machine = machine)
}

// ------------------------------------------------------------------
// Scripted opening (asal initiate_setup_prelude + _opening)
// ------------------------------------------------------------------

/** History ki ek tool call ki halki shakl (prelude ki jaanch ke liye). */
data class SetupHistoryCall(
    val id: String?,
    val name: String?,
    val argumentsJson: String?
)

/** History ke ek sandesh ki halki shakl (prelude ki jaanch ke liye). */
data class SetupHistoryMessage(
    val role: String,
    val content: String? = null,
    val toolCalls: List<SetupHistoryCall> = emptyList(),
    val toolCallId: String? = null
)

/** Opening ki ab tak ki halat: bole gaye shabd + cardon ke jawab. */
class OpeningProgress(
    val saidLines: Set<String>,
    val replies: Map<String, JsonObject>
)

/** Ek card jawab ko "jawab mila" manne wale outcome (asal _ANSWERED). */
private val ANSWERED_OUTCOMES: Set<String> = setOf("submitted", "cancelled")

/**
 * Asal `_opening_step`: ek tool call opening ka kaunsa card
 * hai — "name", "accent", koi aur setup card ho toh "", aur
 * setup_choose hi na ho toh null.
 */
fun openingStepOf(call: SetupHistoryCall): String? {
    if (call.name != "setup_choose") return null
    val args = parseJsonObjectOrEmpty(call.argumentsJson)
    val kind = (args["kind"] as? JsonPrimitive)?.contentOrNull
    if (kind == "accent") return "accent"
    val question = (args["question"] as? JsonPrimitive)?.contentOrNull
    return if (kind == "question" && question == NAME_QUESTION) "name" else ""
}

/**
 * Asal `_opening_so_far`: history se opening ki halat. Koi
 * aur setup card poochha gaya ho toh null (opening khatm).
 * Jawab sirf tab gina jata hai jab outcome submitted ya
 * cancelled ho; bina jawab wala card history me reh sakta
 * hai, uski call se jawab joda jata hai.
 */
fun openingSoFar(history: List<SetupHistoryMessage>): OpeningProgress? {
    val said = mutableSetOf<String>()
    val replies = mutableMapOf<String, JsonObject>()
    val cardByCall = mutableMapOf<String, String>()
    for (message in history) {
        if (message.role == "assistant" && message.content != null) {
            said += message.content
        }
        for (call in message.toolCalls) {
            val step = openingStepOf(call) ?: continue
            if (step.isEmpty()) return null
            if (call.id != null) cardByCall[call.id] = step
        }
        if (message.role == "tool") {
            val step = message.toolCallId?.let { cardByCall[it] } ?: continue
            val reply = parseJsonObjectOrEmpty(message.content)
            val outcome = (reply["outcome"] as? JsonPrimitive)?.contentOrNull
            if (outcome in ANSWERED_OUTCOMES) {
                replies[step] = reply
            }
        }
    }
    return OpeningProgress(said, replies)
}

/**
 * Opening chalane wale surface ka seam: line bolna aur card
 * dikhana. askCard card ka RESULT (JSON object) deta hai —
 * setup_choose ke natije wali shakl; na mile toh khaali.
 */
interface SetupPreludeHost {
    /** Ek line chat me bolo. */
    fun say(line: String)

    /** Card chalao (setup_choose) aur uska natija do. */
    suspend fun askCard(card: JsonObject): JsonObject
}

/**
 * Asal `_opening`: naam card (jawab na mila ho toh), phir
 * salaam wali line, phir accent card. Jo line pehle boli ja
 * chuki ho woh dobara nahi boli jati; accent ka jawab pehle
 * se ho toh kuch nahi hota. Accent card ka natija lautata
 * hai (na chalaya gaya ho toh null).
 */
suspend fun playOpening(host: SetupPreludeHost, progress: OpeningProgress): JsonObject? {
    var nameReply = progress.replies["name"]
    if (nameReply == null) {
        if (SETUP_INTRO !in progress.saidLines) host.say(SETUP_INTRO)
        nameReply = host.askCard(nameCard())
    }
    if ("accent" in progress.replies) return null
    val picked = nameReply["picked"]
    val pickedText = (picked as? JsonPrimitive)?.contentOrNull
    val label = (nameReply["label"] as? JsonPrimitive)?.contentOrNull ?: ""
    val name = if (pickedText == "suggested") {
        label
    } else if (picked != null && picked is JsonPrimitive && picked.isString) {
        pickedText?.trim() ?: ""
    } else {
        ""
    }
    val line = if (name.isNotEmpty()) "Good to meet you, $name." else "Good to meet you."
    if (line !in progress.saidLines) host.say(line)
    return host.askCard(accentCard())
}

/**
 * Asal `initiate_setup_prelude` ki shartein: scripted opening
 * sirf GUI surface par, setup_choose uplabdh ho, sandesh
 * setup header se shuru ho, aur opening ke dono cardon ke
 * jawab abhi baaki hon.
 */
fun initiateSetupPreludeApplies(
    isGuiSurface: Boolean,
    toolsPresent: Set<String>,
    message: String,
    progress: OpeningProgress?
): Boolean {
    if (!isGuiSurface || "setup_choose" !in toolsPresent) return false
    if (!message.startsWith(SETUP_HEADER)) return false
    if (progress == null) return false
    return !progress.replies.keys.containsAll(setOf("name", "accent"))
}

/**
 * Asal `intro_resends`: relaunch ke baad app setup command
 * dobara bhejti hai — jab tak intro unseen hai aur onboarding
 * uplabdh hai, wahi turn ki asal recovery hai.
 */
fun introResends(
    prompt: String,
    isGuiSurface: Boolean,
    onboardingEligible: Boolean,
    intro: String
): Boolean =
    isGuiSurface && prompt.startsWith(SETUP_HEADER) &&
        onboardingEligible && intro == SetupState.INTRO_UNSEEN

/**
 * Asal `setup_cards(facts)` ka Android roop: cardon ko tathyon
 * se milne wala hissa — seekhi hui machine line, fork ki
 * sthir katar, sujhaav (suggest), plugin kaam (Android par
 * abhi khaali — koi desktop plugin-scan nahi hota), pehle se
 * chune hue (preselected) aur handoff ke hisse.
 *
 * Android par machine = yahi phone: kind wiring deta hai
 * ("phone"), spark hamesha false (DGX/RTX Spark desktop
 * hardware hai). Handoff template app ke bundled
 * initiate-setup skill se aata hai (parseHandoffTemplate).
 */
fun setupCardsSeed(
    machineKind: String,
    machineLine: String,
    handoff: HandoffParts
): JsonObject = buildJsonObject {
    put("learned", buildJsonArray { add(JsonPrimitive(machineLine)) })
    put("fork", buildJsonObject {
        put("question", FORK_QUESTION)
        put("options", buildJsonArray { for (row in forkFixedRows(machineKind)) add(row) })
    })
    put("suggest", buildJsonObject {
        put("kind", machineKind)
        put("spark", false)
    })
    put("plugin_tasks", buildJsonObject { })
    put("preselected", buildJsonObject {
        put("connectors", buildJsonArray { })
        put("plugins", buildJsonArray { })
    })
    put("handoff", buildJsonObject {
        put("message", handoff.message)
        put("build", handoff.build)
        put("machine", handoff.machine)
    })
}

/** JSON text se JsonObject; kharab ho toh khaali (asal _json_object). */
internal fun parseJsonObjectOrEmpty(text: String?): JsonObject {
    if (text == null) return JsonObject(emptyMap())
    return try {
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(text)
        parsed as? JsonObject ?: JsonObject(emptyMap())
    } catch (e: Exception) {
        JsonObject(emptyMap())
    }
}
