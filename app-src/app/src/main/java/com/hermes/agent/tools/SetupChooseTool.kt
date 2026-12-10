package com.hermes.agent.tools

import com.hermes.agent.onboarding.FORK_QUESTION
import com.hermes.agent.onboarding.NAME_QUESTION
import com.hermes.agent.onboarding.SetupCardsStore
import com.hermes.agent.onboarding.forkOptions
import com.hermes.agent.onboarding.forkQuestion
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * `setup_choose` — PARITY_LIST §6 (setup/tour/tip line).
 *
 * Asal roop: `tools/setup_choose_tool.py` — setup chat me ek
 * card dikhane wala auzaar: sawal (question), ya accent /
 * theme / layout / connectors / plugins ke picker, ya app ke
 * apne tour / fork / machine_use wale card. Card sawal khud
 * dikhata hai; natija {outcome, picked, label?, said?, next?,
 * handoff?} aata hai aur `next` agla kadam batata hai (cardon
 * ki chain yahi se chalti hai: connectors → plugins → layout
 * → tour → fork).
 *
 * Android roop teen hisso me (ClarifyTool wali tarah):
 * 1. [SetupChooseEngine] — poora card tark (logic) hu-ba-hu:
 *    options ki jaanch asal galtiyon ke saath, app ke bhare
 *    hue card (tour/machine_use/fork ki katar engine hi
 *    bharta hai — model unhe badal nahi sakta), band soochiyon
 *    ki jaanch (connectors/plugins), jawab se natija banana,
 *    `next` wali chain, skip ladder, aur picks ki yaad
 *    (SetupCardsStore me, asal record_cards jaisa).
 * 2. [SetupCardStore] — card dikhane ka intezaar-dhancha
 *    (ClarifyStore jaisa): pending card StateFlow me, jawab
 *    CompletableDeferred se; koi surface jawab na de toh
 *    no_answer (asal desktop callback ke no-reply jaisa).
 * 3. [SetupChooseTool] — ToolHandler; card surface bandha hi
 *    na ho toh asal wali saaf galti ("only available in the
 *    Hermes app") — nakli card kabhi nahi.
 *
 * Pakke niyam:
 * - Naam wale card par account ka naam sirf ek katar (row)
 *   bankar aata hai aur model ko sirf tab dikhta hai jab user
 *   use chune (asal name-card ki suraksha).
 * - Connectors/plugins ki picks aur fork ka chunav cards
 *   state me yaad rehte hain — start_chat ka handoff wahi se
 *   "What setup learned" banata hai.
 * - Koi provider/model/key yaha set nahi hota; setup ka
 *   provider hissa Settings ki maujooda screen se hi hota hai.
 */

/** Card ki ek katar (row): id + label + vaikalpik detail. */
data class SetupOption(
    val id: String,
    val label: String,
    val detail: String? = null
) {
    /** Asal JSON shakl: {id, label, detail?} — isi kram me. */
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("label", label)
        if (detail != null) put("detail", detail)
    }
}

/**
 * Card dikhane wale surface ka seam (asal desktop callback):
 * payload {kind, question, options, multi_select, preselected?}
 * dekar jawab ka raw JSON object milta hai — {picked?, said?,
 * label?} — ya null jab koi jawab hi na aaye (no_answer).
 */
fun interface SetupCardSurface {
    suspend fun showCard(payload: JsonObject): JsonObject?
}

/** Jawab ke intezaar me khada ek setup card (surface ise padhta hai). */
data class PendingSetupCard(
    val id: String,
    val sessionId: String?,
    val payload: JsonObject
)

/**
 * Card surface ka store roop (ClarifyStore wala dhancha):
 * pending card StateFlow me rehta hai — chat screen ya API
 * raasta use padh kar jawab deta hai. Timeout par jawab null
 * (engine use no_answer banata hai, asal no-reply jaisa).
 * Turn cancel par intezaar CancellationException se tut-ta
 * hai — nigla nahi jata.
 */
class SetupCardStore(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) : SetupCardSurface {

    private val _pendingCards = MutableStateFlow<List<PendingSetupCard>>(emptyList())

    /** Abhi jawab ke intezaar wale card — surfaces isi ko dekhenge. */
    val pendingCards: StateFlow<List<PendingSetupCard>> = _pendingCards.asStateFlow()

    private val waiting = ConcurrentHashMap<String, CompletableDeferred<JsonObject?>>()

    override suspend fun showCard(payload: JsonObject): JsonObject? =
        showCard(sessionId = null, payload = payload)

    /** Session ke saath card dikhao (pending me session bhi rehta hai). */
    suspend fun showCard(sessionId: String?, payload: JsonObject): JsonObject? {
        val pending = PendingSetupCard(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            payload = payload
        )
        val deferred = CompletableDeferred<JsonObject?>()
        waiting[pending.id] = deferred
        _pendingCards.value = _pendingCards.value + pending
        try {
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            waiting.remove(pending.id)
            _pendingCards.value = _pendingCards.value.filterNot { it.id == pending.id }
        }
    }

    /** Surface ka jawab bhejo; card pending ho tabhi asar hota hai. */
    fun answer(cardId: String, reply: JsonObject?): Boolean =
        waiting[cardId]?.complete(reply) ?: false

    /** Bina jawab card band karo (jawab null = no_answer). */
    fun dismiss(cardId: String): Boolean = answer(cardId, null)

    companion object {
        /** Clarify wala hi gateway default (3600s) — card ka intezaar bhi wahi. */
        const val DEFAULT_TIMEOUT_MS: Long = 3600 * 1000L
    }
}

/**
 * setup_choose ka poora tark (asal setup_choose_tool ka
 * function-by-function port). Saari nirbharataein (surface,
 * cards store, band-soochi jaanch, naam sujhaav, fork seed)
 * seam hain — jaanch me nakli chalti hain.
 */
class SetupChooseEngine(
    private val cardsStore: SetupCardsStore,
    private val surfaceProvider: () -> SetupCardSurface?,
    private val suggestedNameRow: () -> String? = { null },
    private val connectorsClosed: () -> String? = { NO_CONNECTORS },
    private val pluginsClosed: () -> String? = { null },
    private val forkSeed: () -> JsonObject = { JsonObject(emptyMap()) }
) {

    /**
     * Ek card chalao aur natije ka JSON string do (asal
     * setup_choose_tool). Galti par ToolJson.error wali shakl.
     */
    suspend fun choose(
        kind: String,
        question: String,
        options: JsonElement?,
        multiSelect: Boolean,
        sessionId: String?
    ): String {
        val surface = surfaceProvider()
            ?: return ToolJson.error("setup_choose is only available in the Hermes app.")
        if (kind !in KINDS) {
            return ToolJson.error("kind must be one of: ${KINDS.joinToString(", ")}.")
        }
        val text = question.trim()
        if (text.isEmpty()) {
            return ToolJson.error("question must be non-empty text.")
        }
        val (normalized, error) = if (kind in APP_ROWS) {
            null to null
        } else {
            normalizeOptions(options)
        }
        if (error != null) return ToolJson.error(error)
        val payloadMulti = multiSelect && (normalized != null || kind != "question")
        val card = cardJson(kind, text, payloadMulti, normalized)
        return try {
            var cards: JsonObject = if (sessionId != null) {
                cardsStore.readCards(sessionId)
            } else {
                JsonObject(emptyMap())
            }
            if (kind == "fork" && "fork" !in cards) {
                // Compression ne conversation ko nayi id di thi,
                // isliye iske setup turn ne yaha kuch nahi rakha —
                // tathyon se dobara bharo (asal raasta).
                cards = JsonObject(cards + forkSeed())
            }
            val closed = if (kind in CLOSED_KINDS && normalized == null) {
                if (kind == "connectors") connectorsClosed() else pluginsClosed()
            } else {
                null
            }
            if (closed != null) {
                return encodeJson(
                    buildJsonObject {
                        put("outcome", "no_answer")
                        put("picked", JsonNull)
                        put("notice", closed)
                        put("next", thenText(kind, cards, picked = null))
                    }
                )
            }
            var payload = buildJsonObject {
                put("kind", kind)
                put("question", text)
                put("options", normalized?.let { opts -> buildJsonArray { for (o in opts) add(o.toJson()) } } ?: JsonNull)
                put("multi_select", payloadMulti)
            }
            payload = applyAppFilled(payload, kind, cards)
            if (kind == "question" && text == NAME_QUESTION) {
                val rows = suggestedNameRow()?.let { listOf(SetupOption("suggested", it)) }
                payload = JsonObject(
                    payload + mapOf(
                        "options" to (rows?.let { r -> buildJsonArray { for (o in r) add(o.toJson()) } } ?: JsonNull),
                        "multi_select" to JsonPrimitive(false)
                    )
                )
            }
            val reply = surface.showCard(payload)
            var result = resultFromReply(reply, payloadOptions(payload))
            if (kind == "question" && text == NAME_QUESTION &&
                result.outcome() == "typed"
            ) {
                // Composer naam wale card ka jawab uske free-text
                // ki tarah deta hai: shabd hi naam hai.
                result = buildJsonObject {
                    put("outcome", "submitted")
                    put("picked", result["said"] ?: JsonNull)
                }
            }
            val (extra, stateAfterFollowUp) = followUp(kind, card, result, payloadOptions(payload), cards)
            val state = remember(kind, text, result, stateAfterFollowUp)
            if (sessionId != null && state != cards) {
                cardsStore.recordCards(sessionId, state)
            }
            encodeJson(JsonObject(result + extra))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolJson.error("Failed to get user input: ${e.message ?: e.toString()}")
        }
    }

    /** App ke bhare hisse (asal _APP_FILLED): model inhe na badal sakta hai, na gira sakta hai. */
    private fun applyAppFilled(payload: JsonObject, kind: String, cards: JsonObject): JsonObject {
        val preselected = (cards["preselected"] as? JsonObject)
        fun preselectedFor(key: String): JsonArray =
            (preselected?.get(key) as? JsonArray) ?: JsonArray(emptyList())
        return when (kind) {
            "tour" -> JsonObject(
                payload + mapOf(
                    "options" to buildJsonArray { for (o in TOUR_ROWS) add(o.toJson()) },
                    "multi_select" to JsonPrimitive(false)
                )
            )
            "machine_use" -> JsonObject(
                payload + mapOf(
                    "options" to buildJsonArray { for (o in MACHINE_USE_ROWS) add(o.toJson()) },
                    "multi_select" to JsonPrimitive(false)
                )
            )
            "fork" -> JsonObject(
                payload + mapOf(
                    "options" to forkOptions(cards),
                    "multi_select" to JsonPrimitive(false)
                )
            )
            "connectors" -> JsonObject(
                payload + mapOf(
                    "preselected" to preselectedFor("connectors"),
                    "multi_select" to JsonPrimitive(true)
                )
            )
            "plugins" -> JsonObject(
                payload + mapOf(
                    "preselected" to preselectedFor("plugins"),
                    "multi_select" to JsonPrimitive(true)
                )
            )
            else -> payload
        }
    }

    companion object {
        /** Cardon ke saare kind (asal KINDS, isi kram me). */
        val KINDS: List<String> = listOf(
            "question", "accent", "theme", "layout", "connectors",
            "plugins", "tour", "fork", "machine_use"
        )

        /** Ek card par zyada se zyada katar (asal MAX_OPTIONS). */
        const val MAX_OPTIONS: Int = 12

        /** Katar model nahi, app bharta hai (asal _APP_ROWS). */
        private val APP_ROWS: Set<String> = setOf("tour", "machine_use", "fork")

        /** Band-soochi ki jaanch wale kind (asal _CLOSED ke keys). */
        private val CLOSED_KINDS: Set<String> = setOf("connectors", "plugins")

        /** Tour card ki sthir katar (asal _TOUR_ROWS, hu-ba-hu). */
        val TOUR_ROWS: List<SetupOption> = listOf(
            SetupOption("basics", "Quick tour"),
            SetupOption("tour", "Show me everything"),
            SetupOption("none", "Skip, let's build something")
        )

        /** Machine_use card ki sthir katar (asal _MACHINE_USE_ROWS, hu-ba-hu). */
        val MACHINE_USE_ROWS: List<SetupOption> = listOf(
            SetupOption("work", "Work"),
            SetupOption("gaming", "Gaming"),
            SetupOption("school", "School"),
            SetupOption("creative", "Creative"),
            SetupOption("mix", "A bit of everything")
        )

        /** Koi jawab na aaye toh notice (asal _NO_ANSWER, hu-ba-hu). */
        const val NO_ANSWER: String =
            "The card got no answer: it timed out, the turn was interrupted, or no Hermes desktop " +
                "window answered."

        /** Connectors band hone ki wajah (asal _NO_CONNECTORS, hu-ba-hu). */
        const val NO_CONNECTORS: String =
            "Connecting apps needs a Nous account (free) and none is signed in here, so no card was shown; " +
                "it can be set up later."

        /** Plugins band hone ki wajah (asal _NO_PLUGINS, hu-ba-hu). */
        const val NO_PLUGINS: String =
            "No plugins on the list run on this computer, so no card was shown."

        /** Fork se aage, band cardon ki seedhi (asal _SKIP_LADDER, hu-ba-hu). */
        val SKIP_LADDER: List<String> = listOf(
            "No question: send a kind='question' card with three or four first tasks built from the scan and the apps they picked.",
            "Send a kind='question' card with ONE concrete first task built from the scan and the apps they picked; when they pick it, hand off with start_chat.",
            "Stop setup: say only \"It's all yours, and this chat stays here if you want a hand.\" No card and no handoff."
        )

        /** Vague ask par seedha handoff (asal _FIGURE, hu-ba-hu). */
        const val FIGURE_NEXT: String =
            "Hand off now with start_chat; the ask is \"Let's figure out a first task together.\""

        /** Machine_use band ho toh (asal _MACHINE_USE_SKIPPED, hu-ba-hu). */
        const val MACHINE_USE_SKIPPED: String =
            "Hand off with the machine-setup plan and leave their use out."

        /** Typed jawab par card dobara bhejne ki hidayat (asal _RESEND). */
        const val RESEND_NEXT: String =
            "If this text does not answer the card, answer it in a sentence or two, then send this card again in " +
                "the same turn: {card}"

        /** Katar se na milne wale typed shabd (asal _TYPED). */
        const val TYPED_NEXT: String =
            "They typed this instead of picking. Reply to it in a sentence or two, then send this card again in the " +
                "same turn so they can pick: {card}"

        /** Pehle-kaam wale card par typed shabd khud kaam ho sakte hain (asal _TYPED_TASK). */
        const val TYPED_TASK_NEXT: String =
            "They typed this instead of picking. If it names a task, that is their first task: hand off with it. " +
                "Otherwise reply to it in a sentence or two, then send this card again in the same turn: {card}"

        /** Handoff me yaad rehne wale picks (asal _REMEMBERED). */
        private val REMEMBERED: Set<String> = setOf("connectors", "plugins", "layout")

        /**
         * Asal `_card`: next wali hidayaton me jaane wala card
         * JSON — compact, isi key kram me (kind, question,
         * options, multi_select).
         */
        fun cardJson(kind: String, question: String, multiSelect: Boolean, options: List<SetupOption>?): String {
            val obj = buildJsonObject {
                put("kind", kind)
                put("question", question)
                put("options", buildJsonArray {
                    for (o in options ?: emptyList()) add(o.toJson())
                })
                put("multi_select", multiSelect)
            }
            return Json.encodeToString(JsonElement.serializer(), obj)
        }

        /**
         * Asal `_normalize_options`: model ki options ki jaanch.
         * Lautta hai (saaf ki hui katar ya null, galti ya null) —
         * null katar = app ki apni soochi / free text.
         */
        fun normalizeOptions(options: JsonElement?): Pair<List<SetupOption>?, String?> {
            if (options == null || options is JsonNull) return null to null
            if (options is JsonArray && options.isEmpty()) return null to null
            if (options !is JsonArray) {
                return null to "options must be an array of {id, label, detail?}; [] for the app's list or free text."
            }
            if (options.size > MAX_OPTIONS) {
                return null to "options has ${options.size} entries; the limit is $MAX_OPTIONS."
            }
            val normalized = ArrayList<SetupOption>()
            val seen = HashSet<String>()
            for ((index, item) in options.withIndex()) {
                val obj = item as? JsonObject
                    ?: return null to "options[$index] must be an object with id and label."
                val idEl = obj["id"]
                val labelEl = obj["label"]
                val detailEl = obj["detail"]
                val id = (idEl as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                if (id == null || id.isBlank()) {
                    return null to "options[$index].id must be non-empty text."
                }
                val label = (labelEl as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                if (label == null || label.isBlank()) {
                    return null to "options[$index].label must be non-empty text."
                }
                if (detailEl != null && detailEl !is JsonNull &&
                    !(detailEl is JsonPrimitive && detailEl.isString)
                ) {
                    return null to "options[$index].detail must be text."
                }
                val detail = (detailEl as? JsonPrimitive)?.contentOrNull
                val trimmedId = id.trim()
                if (trimmedId in seen) {
                    return null to "options[$index].id ${pyRepr(trimmedId)} repeats an earlier id."
                }
                seen += trimmedId
                normalized += SetupOption(
                    id = trimmedId,
                    label = label.trim(),
                    detail = detail?.trim()?.takeIf { it.isNotEmpty() }
                )
            }
            return normalized to null
        }

        /**
         * Asal `_result`: surface ke jawab se natija. Jawab
         * `said` sirf tab deta hai jab text card ki kataron se
         * id/label se milaya gaya ho — isliye said = typed.
         */
        fun resultFromReply(reply: JsonObject?, options: List<SetupOption>?): JsonObject {
            if (reply == null) {
                return buildJsonObject {
                    put("outcome", "no_answer")
                    put("picked", JsonNull)
                    put("notice", NO_ANSWER)
                }
            }
            val said = (reply["said"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (said != null && said.isNotBlank()) {
                return buildJsonObject {
                    put("outcome", "typed")
                    put("picked", JsonNull)
                    put("said", said.trim())
                }
            }
            val picked = reply["picked"]
            if (picked == null || picked is JsonNull) {
                return buildJsonObject {
                    put("outcome", "cancelled")
                    put("picked", JsonNull)
                }
            }
            val labels: Map<String, String> =
                options?.associate { it.id to it.label } ?: emptyMap()
            val named = reply["label"]
            var label: JsonElement? = null
            val pickedText = (picked as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (picked is JsonArray && picked.any { el ->
                    (el as? JsonPrimitive)?.contentOrNull in labels
                }
            ) {
                label = buildJsonArray {
                    for (el in picked) {
                        val key = (el as? JsonPrimitive)?.contentOrNull
                        add(JsonPrimitive(key?.let { labels[it] } ?: key ?: ""))
                    }
                }
            } else if (pickedText != null && pickedText in labels) {
                label = JsonPrimitive(labels.getValue(pickedText))
            } else if (pickedText != null && named is JsonPrimitive && named.isString &&
                !named.content.isNullOrBlank()
            ) {
                label = JsonPrimitive(named.content.trim())
            } else if (picked is JsonArray && named is JsonArray &&
                named.size == picked.size &&
                named.all { it is JsonPrimitive && it.isString }
            ) {
                label = named
            }
            return buildJsonObject {
                put("outcome", "submitted")
                put("picked", picked)
                if (label != null) put("label", label)
            }
        }

        /** Payload ke options ko SetupOption soochi me (natije ke label ke liye). */
        fun payloadOptions(payload: JsonObject): List<SetupOption>? {
            val arr = payload["options"] as? JsonArray ?: return null
            return arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val label = (obj["label"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                SetupOption(id, label, (obj["detail"] as? JsonPrimitive)?.contentOrNull)
            }
        }

        /** Ek card ke baad wala card (asal _THEN ki chain). */
        fun thenText(kind: String, cards: JsonObject, picked: String?): String? = when (kind) {
            "connectors" -> "Send card plugins: " +
                cardJson("plugins", "Want any of these?", multiSelect = true, options = null)
            "plugins" -> "Send card layout: " +
                cardJson("layout", "Which layout?", multiSelect = false, options = null)
            "layout" -> "Send card tour: " +
                cardJson("tour", "Want a look around first?", multiSelect = false, options = null)
            "tour" -> (
                (if (picked == "basics" || picked == "tour") {
                    "After the gui_tour call, send"
                } else {
                    "No tour. Send"
                }) + " card fork in this same turn: " +
                    cardJson("fork", forkQuestion(cards), multiSelect = false, options = null)
                )
            else -> null
        }

        /**
         * Asal `_follow_up`: is jawab ke saath `next` (aur fork
         * se `handoff`) aur cards state ka naya roop. Lautta
         * hai (extra, state).
         */
        fun followUp(
            kind: String,
            card: String,
            result: JsonObject,
            rows: List<SetupOption>?,
            cards: JsonObject
        ): Pair<Map<String, JsonElement>, JsonObject> {
            var state = cards
            val extra = LinkedHashMap<String, JsonElement>()
            val outcome = result.outcome()
            val picked = result["picked"]
            val pickedText = (picked as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (outcome == "no_answer") return extra to state
            if (kind == "fork") {
                val plan = if (pickedText == "machine") "machine" else "build"
                val handoff = cards["handoff"] as? JsonObject
                if (handoff != null && handoff.isNotEmpty() &&
                    (state["plan_sent"] as? JsonPrimitive)?.contentOrNull != plan
                ) {
                    extra["handoff"] = buildJsonObject {
                        put("message", handoff["message"] ?: JsonNull)
                        put("plan", handoff[plan] ?: JsonNull)
                    }
                    state = JsonObject(state + ("plan_sent" to JsonPrimitive(plan)))
                }
                state = JsonObject(state + ("fork_seen" to JsonPrimitive(true)))
            }
            if (outcome == "typed") {
                val taskCard = kind == "fork" ||
                    (kind == "question" && state.boolOrFalse("fork_seen"))
                extra["next"] = JsonPrimitive(
                    (if (taskCard) TYPED_TASK_NEXT else TYPED_NEXT).replace("{card}", card)
                )
                return extra to state
            }
            val step = (state["step"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: -1
            val skipped = outcome == "cancelled"
            when {
                skipped && kind == "machine_use" -> {
                    extra["next"] = JsonPrimitive(MACHINE_USE_SKIPPED)
                }
                skipped && (kind == "fork" ||
                    (kind == "question" && state.boolOrFalse("fork_seen"))) -> {
                    val shape = if (kind == "fork" || rows.isNullOrEmpty()) {
                        0
                    } else if (rows.size == 1) {
                        2
                    } else {
                        1
                    }
                    val newStep = minOf(maxOf(step + 1, shape), SKIP_LADDER.size - 1)
                    state = JsonObject(state + ("step" to JsonPrimitive(newStep)))
                    extra["next"] = JsonPrimitive(SKIP_LADDER[newStep])
                }
                kind == "fork" && pickedText == "figure" -> {
                    extra["next"] = JsonPrimitive(FIGURE_NEXT)
                }
                outcome == "submitted" && pickedText != null && !rows.isNullOrEmpty() &&
                    rows.none { it.id == pickedText } -> {
                    extra["next"] = JsonPrimitive(RESEND_NEXT.replace("{card}", card))
                }
                kind in THEN_KINDS -> {
                    thenText(kind, cards, pickedText)?.let { extra["next"] = JsonPrimitive(it) }
                }
            }
            return extra to state
        }

        /** _THEN wale kind (followUp ke aakhri hisse ke liye). */
        private val THEN_KINDS: Set<String> = setOf("connectors", "plugins", "layout", "tour")

        /**
         * Asal `_remember`: jama hue jawab se yaad — naam,
         * connectors/plugins/layout ke picks (label se),
         * unke ids, aur fork ka chunav.
         */
        fun remember(kind: String, question: String, result: JsonObject, state: JsonObject): JsonObject {
            if (result.outcome() != "submitted") return state
            val picked = result["picked"] ?: JsonNull
            if (kind == "fork") {
                return JsonObject(state + ("fork_pick" to picked))
            }
            val key = when {
                kind == "question" && question == NAME_QUESTION -> "name"
                kind in REMEMBERED -> kind
                else -> return state
            }
            val label = result["label"]
            val picks = (state["picks"] as? JsonObject) ?: JsonObject(emptyMap())
            var updated = JsonObject(
                state + ("picks" to JsonObject(picks + (key to (label ?: picked))))
            )
            if ((kind == "connectors" || kind == "plugins") && picked is JsonArray) {
                val pickIds = (updated["pick_ids"] as? JsonObject) ?: JsonObject(emptyMap())
                updated = JsonObject(updated + ("pick_ids" to JsonObject(pickIds + (kind to picked))))
            }
            return updated
        }

        /** Python ke repr jaisa chhota roop (galti ke sandesh ke liye). */
        internal fun pyRepr(value: String): String {
            val quote = if (value.contains('\'')) '"' else '\''
            val escaped = value
                .replace("\\", "\\\\")
                .replace(quote.toString(), "\\" + quote)
            return "$quote$escaped$quote"
        }

        internal fun encodeJson(obj: JsonObject): String =
            Json.encodeToString(JsonElement.serializer(), obj)
    }
}

/** Natije ka outcome patta. */
private fun JsonObject.outcome(): String? =
    (this["outcome"] as? JsonPrimitive)?.contentOrNull

/** JsonObject me bool patta (na ho toh false). */
private fun JsonObject.boolOrFalse(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.contentOrNull == "true"

/**
 * `setup_choose` ka ToolHandler roop — asal schema aur bayan
 * hu-ba-hu. Session id dispatch args se aata hai
 * (needsSessionId) — asal me bhi woh kwarg se aata tha,
 * model ke args se nahi.
 */
class SetupChooseTool(
    private val engine: SetupChooseEngine
) : ToolHandler {

    override val name: String = "setup_choose"

    override val toolsets: Set<String> = setOf(Toolsets.SETUP)

    override val needsSessionId: Boolean = true

    override val description: String =
        "Ask the user one thing in the setup chat through a card: a question, a " +
            "picker for accent, theme, layout, connectors or plugins, or the app's own " +
            "tour offer, fork or machine_use rows. The card shows `question` itself, so " +
            "your message text must not repeat it. Always send `options`: [] shows the " +
            "app's own list for the pickers, tour, fork and machine_use, and free text " +
            "for kind='question'. With options the user may still type an answer. " +
            "multi_select lets the user pick several rows. Result: {outcome, picked, " +
            "label?, said?, next?, handoff?}. outcome is submitted, typed, cancelled or " +
            "no_answer (with a notice saying why; an app list with nothing to offer " +
            "returns it at once, with no card). typed means the user wrote words that " +
            "match no row: `said` holds them and nothing was picked. picked is the " +
            "chosen option id (or the free-text answer) as a string, or a list of ids " +
            "with multi_select; label is the name the user saw " +
            "for each pick, so say the label, never the id. " +
            "Do what `next` says. `handoff` holds the handoff message's parts and plan."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "kind": {
              "type": "string",
              "enum": ["question", "accent", "theme", "layout", "connectors", "plugins", "tour", "fork", "machine_use"],
              "description": "question, a picker, or the app's tour, fork or machine_use rows."
            },
            "question": {
              "type": "string",
              "description": "The card's heading; do not repeat it in your message."
            },
            "options": {
              "type": "array",
              "minItems": 0,
              "maxItems": 12,
              "description": "Rows to offer; [] for the app's own list (free text for kind='question').",
              "items": {
                "type": "object",
                "properties": {
                  "id": {"type": "string"},
                  "label": {"type": "string"},
                  "detail": {"type": "string"}
                },
                "required": ["id", "label"]
              }
            },
            "multi_select": {"type": "boolean", "description": "Let the user pick several rows."}
          },
          "required": ["kind", "question", "options"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val kind = with(ToolJson) { args.string("kind") } ?: ""
        val question = with(ToolJson) { args.string("question") } ?: ""
        val multiSelect = with(ToolJson) { args.bool("multi_select") }
        val sessionId = with(ToolJson) { args.string("session_id") }
        return engine.choose(kind, question, args["options"], multiSelect, sessionId)
    }
}
