package com.hermes.agent.tools

import com.hermes.agent.onboarding.BuiltinTour
import com.hermes.agent.onboarding.FileSetupCardsStore
import com.hermes.agent.onboarding.FileSetupStateStore
import com.hermes.agent.onboarding.HandoffParts
import com.hermes.agent.onboarding.NAME_QUESTION
import com.hermes.agent.onboarding.OnboardingSeenStore
import com.hermes.agent.onboarding.OpeningProgress
import com.hermes.agent.onboarding.PLAIN_INTRO_NOTE
import com.hermes.agent.onboarding.PROFILE_BUILD_FLAG
import com.hermes.agent.onboarding.SETUP_HEADER
import com.hermes.agent.onboarding.SETUP_INTRO
import com.hermes.agent.onboarding.SETUP_INTRO_FLAG
import com.hermes.agent.onboarding.SetupHistoryCall
import com.hermes.agent.onboarding.SetupHistoryMessage
import com.hermes.agent.onboarding.SetupPreludeHost
import com.hermes.agent.onboarding.SetupState
import com.hermes.agent.onboarding.displaySetupState
import com.hermes.agent.onboarding.firstContactTurnNote
import com.hermes.agent.onboarding.forkOptions
import com.hermes.agent.onboarding.initiateSetupPreludeApplies
import com.hermes.agent.onboarding.introResends
import com.hermes.agent.onboarding.openingSoFar
import com.hermes.agent.onboarding.parseHandoffTemplate
import com.hermes.agent.onboarding.playOpening
import com.hermes.agent.onboarding.profileBuildMode
import com.hermes.agent.onboarding.settleReturningUser
import com.hermes.agent.onboarding.setupCardsSeed
import com.hermes.agent.onboarding.setupCommand
import com.hermes.agent.onboarding.suggestedName
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private var passed = 0
private var failed = 0

private fun check(name: String, cond: Boolean) {
    if (cond) {
        passed++
        println("PASS $name")
    } else {
        failed++
        println("FAIL $name")
    }
}

private fun j(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

private fun errOf(resultJson: String): String? = j(resultJson).str("error")

private class FakeSeenStore : OnboardingSeenStore {
    val seen = mutableSetOf<String>()
    override fun isSeen(flag: String): Boolean = flag in seen
    override fun markSeen(flag: String): Boolean {
        seen += flag
        return true
    }
}

private class FakeSurface(
    var reply: JsonObject? = null,
    var failure: Exception? = null
) : SetupCardSurface {
    var calls = 0
    var lastPayload: JsonObject? = null
    override suspend fun showCard(payload: JsonObject): JsonObject? {
        calls++
        lastPayload = payload
        failure?.let { throw it }
        return reply
    }
}

private fun engine(
    cardsStore: FileSetupCardsStore,
    surface: FakeSurface?,
    suggested: String? = null,
    connectorsClosed: () -> String? = { SetupChooseEngine.NO_CONNECTORS },
    forkSeed: () -> JsonObject = { JsonObject(emptyMap()) }
): SetupChooseEngine = SetupChooseEngine(
    cardsStore = cardsStore,
    surfaceProvider = { surface },
    suggestedNameRow = { suggested },
    connectorsClosed = connectorsClosed,
    forkSeed = forkSeed
)

fun main() = runBlocking {
    val tmp = Files.createTempDirectory("setup-gui-test").toFile()

    // ------------------------------------------------ normalizeOptions
    run {
        val (n1, e1) = SetupChooseEngine.normalizeOptions(null)
        check("norm null -> app list", n1 == null && e1 == null)
        val (n2, e2) = SetupChooseEngine.normalizeOptions(JsonArray(emptyList()))
        check("norm [] -> app list", n2 == null && e2 == null)
        val (_, e3) = SetupChooseEngine.normalizeOptions(JsonPrimitive("x"))
        check(
            "norm non-array error",
            e3 == "options must be an array of {id, label, detail?}; [] for the app's list or free text."
        )
        val many = JsonArray((1..13).map { j("""{"id":"i$it","label":"L$it"}""") })
        val (_, e4) = SetupChooseEngine.normalizeOptions(many)
        check("norm 13 error", e4 == "options has 13 entries; the limit is 12.")
        val (_, e5) = SetupChooseEngine.normalizeOptions(Json.parseToJsonElement("""["x"]"""))
        check("norm non-object error", e5 == "options[0] must be an object with id and label.")
        val (_, e6) = SetupChooseEngine.normalizeOptions(Json.parseToJsonElement("""[{"id":" ","label":"A"}]"""))
        check("norm blank id error", e6 == "options[0].id must be non-empty text.")
        val (_, e7) = SetupChooseEngine.normalizeOptions(Json.parseToJsonElement("""[{"id":"a","label":""}]"""))
        check("norm blank label error", e7 == "options[0].label must be non-empty text.")
        val (_, e8) = SetupChooseEngine.normalizeOptions(Json.parseToJsonElement("""[{"id":"a","label":"A","detail":5}]"""))
        check("norm bad detail error", e8 == "options[0].detail must be text.")
        val (_, e9) = SetupChooseEngine.normalizeOptions(
            Json.parseToJsonElement("""[{"id":"a","label":"A"},{"id":"a","label":"B"}]""")
        )
        check("norm dup id error", e9 == "options[1].id 'a' repeats an earlier id.")
        val (n10, e10) = SetupChooseEngine.normalizeOptions(
            Json.parseToJsonElement("""[{"id":" a ","label":" A ","detail":"  "}]""")
        )
        check(
            "norm trims, empty detail dropped",
            e10 == null && n10 == listOf(SetupOption("a", "A", null))
        )
    }

    // ------------------------------------------------ resultFromReply
    run {
        val rows = listOf(SetupOption("a", "Alpha"), SetupOption("b", "Beta"))
        val r0 = SetupChooseEngine.resultFromReply(null, rows)
        check(
            "reply null -> no_answer",
            r0.str("outcome") == "no_answer" && r0.str("notice") == SetupChooseEngine.NO_ANSWER
        )
        val r1 = SetupChooseEngine.resultFromReply(j("""{"said":"  hello "}"""), rows)
        check("reply said -> typed trimmed", r1.str("outcome") == "typed" && r1.str("said") == "hello")
        val r2 = SetupChooseEngine.resultFromReply(j("""{}"""), rows)
        check("reply {} -> cancelled", r2.str("outcome") == "cancelled")
        val r3 = SetupChooseEngine.resultFromReply(j("""{"picked":"a"}"""), rows)
        check(
            "reply picked -> label from rows",
            r3.str("outcome") == "submitted" && r3.str("label") == "Alpha"
        )
        val r4 = SetupChooseEngine.resultFromReply(j("""{"picked":["a","x"]}"""), rows)
        check(
            "reply picked list -> labels mixed",
            r4.arr("label")?.map { it.jsonPrimitive.content } == listOf("Alpha", "x")
        )
        val r5 = SetupChooseEngine.resultFromReply(j("""{"picked":"z","label":" Zed "}"""), rows)
        check("reply picked -> reply label trimmed", r5.str("label") == "Zed")
        val r6 = SetupChooseEngine.resultFromReply(
            j("""{"picked":["p","q"],"label":["Pea","Cue"]}"""), null
        )
        check(
            "reply picked list -> reply label list",
            r6.arr("label")?.map { it.jsonPrimitive.content } == listOf("Pea", "Cue")
        )
    }

    // ------------------------------------------------ engine: guards
    run {
        val cards = FileSetupCardsStore(File(tmp, "cards-a"))
        val noSurface = engine(cards, null)
        val r = noSurface.choose("question", "Q?", null, false, "s0")
        check(
            "engine no surface error",
            errOf(r) == "setup_choose is only available in the Hermes app."
        )
        val surface = FakeSurface()
        val eng = engine(cards, surface)
        val r2 = eng.choose("bogus", "Q?", null, false, "s0")
        check(
            "engine bad kind error",
            errOf(r2) == "kind must be one of: question, accent, theme, layout, connectors, plugins, tour, fork, machine_use."
        )
        val r3 = eng.choose("question", "   ", null, false, "s0")
        check("engine empty question error", errOf(r3) == "question must be non-empty text.")
        surface.failure = RuntimeException("boom")
        val r4 = eng.choose("question", "Q?", null, false, "s0")
        check("engine surface throw", errOf(r4) == "Failed to get user input: boom")
        surface.failure = null
        surface.reply = null
        val r5 = j(eng.choose("accent", "Which colour?", null, false, "s0"))
        check(
            "engine no reply -> no_answer",
            r5.str("outcome") == "no_answer" && r5.str("notice") == SetupChooseEngine.NO_ANSWER
        )
    }

    // ------------------------------------------------ engine: name card
    run {
        val cards = FileSetupCardsStore(File(tmp, "cards-b"))
        val surface = FakeSurface(reply = j("""{"picked":"suggested","label":"Radhe Solanki"}"""))
        val eng = engine(cards, surface, suggested = "Radhe Solanki")
        val r = j(eng.choose("question", NAME_QUESTION, JsonArray(emptyList()), false, "sn"))
        val payloadOptions = surface.lastPayload!!.arr("options")!!
        check(
            "name card payload = suggested row only",
            payloadOptions.size == 1 &&
                (payloadOptions[0] as JsonObject).str("id") == "suggested" &&
                (payloadOptions[0] as JsonObject).str("label") == "Radhe Solanki" &&
                surface.lastPayload!!.str("multi_select") == "false"
        )
        check(
            "name card submitted",
            r.str("outcome") == "submitted" && r.str("picked") == "suggested"
        )
        val saved = cards.readCards("sn")
        check(
            "name pick remembered by label",
            (saved["picks"] as JsonObject).str("name") == "Radhe Solanki"
        )

        // Typed naam — asal quirk: submitted + RESEND next (card options [])
        val surface2 = FakeSurface(reply = j("""{"said":"Radhe"}"""))
        val eng2 = engine(cards, surface2, suggested = "Radhe Solanki")
        val r2 = j(eng2.choose("question", NAME_QUESTION, JsonArray(emptyList()), false, "sn2"))
        check(
            "typed name -> submitted with picked = said",
            r2.str("outcome") == "submitted" && r2.str("picked") == "Radhe"
        )
        val expectedCard = SetupChooseEngine.cardJson("question", NAME_QUESTION, false, null)
        check(
            "typed name -> RESEND next with empty-options card",
            r2.str("next") == SetupChooseEngine.RESEND_NEXT.replace("{card}", expectedCard) &&
                expectedCard.contains("\"options\":[]")
        )
        val saved2 = cards.readCards("sn2")
        check(
            "typed name remembered",
            (saved2["picks"] as JsonObject).str("name") == "Radhe"
        )
    }

    // ------------------------------------------------ engine: tour + THEN chain
    run {
        val cards = FileSetupCardsStore(File(tmp, "cards-c"))
        val surface = FakeSurface(reply = j("""{"picked":"basics"}"""))
        val eng = engine(cards, surface)
        val r = j(eng.choose("tour", "Want a look around first?", null, false, "st"))
        val payloadIds = surface.lastPayload!!.arr("options")!!
            .map { (it as JsonObject).str("id") }
        check("tour payload rows are the app rows", payloadIds == listOf("basics", "tour", "none"))
        val forkCard = SetupChooseEngine.cardJson("fork", "Know what you'd like it to make?", false, null)
        check(
            "tour basics -> gui_tour then fork next",
            r.str("next") == "After the gui_tour call, send card fork in this same turn: $forkCard"
        )
        surface.reply = j("""{"picked":"none"}""")
        val r2 = j(eng.choose("tour", "Want a look around first?", null, false, "st"))
        check(
            "tour none -> No tour next",
            r2.str("next") == "No tour. Send card fork in this same turn: $forkCard"
        )

        // connectors band (default) — card dikhta hi nahi
        val surface3 = FakeSurface()
        val eng3 = engine(cards, surface3)
        val r3 = j(eng3.choose("connectors", "Which of these do you use?", null, true, "st"))
        check(
            "connectors closed -> no_answer + notice + plugins next, no card shown",
            r3.str("outcome") == "no_answer" &&
                r3.str("notice") == SetupChooseEngine.NO_CONNECTORS &&
                r3.str("next")?.startsWith("Send card plugins: ") == true &&
                surface3.calls == 0
        )

        // connectors khula — preselected + pick_ids yaad
        cards.recordCards(
            "sc",
            j("""{"preselected":{"connectors":["gmail"],"plugins":[]}}""")
        )
        val surface4 = FakeSurface(
            reply = j("""{"picked":["gmail","calendar"],"label":["Gmail","Calendar"]}""")
        )
        val eng4 = engine(cards, surface4, connectorsClosed = { null })
        val r4 = j(eng4.choose("connectors", "Which of these do you use?", null, true, "sc"))
        check(
            "connectors payload preselected + multi",
            surface4.lastPayload!!.arr("preselected")!!.map { it.jsonPrimitive.content } ==
                listOf("gmail") && surface4.lastPayload!!.str("multi_select") == "true"
        )
        check(
            "connectors submitted labels",
            r4.arr("label")?.map { it.jsonPrimitive.content } == listOf("Gmail", "Calendar") &&
                r4.str("next")?.startsWith("Send card plugins: ") == true
        )
        val savedC = cards.readCards("sc")
        check(
            "connectors picks + pick_ids remembered",
            (savedC["picks"] as JsonObject).arr("connectors")!!
                .map { it.jsonPrimitive.content } == listOf("Gmail", "Calendar") &&
                (savedC["pick_ids"] as JsonObject).arr("connectors")!!
                    .map { it.jsonPrimitive.content } == listOf("gmail", "calendar")
        )

        // plugins -> layout, layout -> tour
        surface4.reply = j("""{"picked":["blender"],"label":["Blender"]}""")
        val r5 = j(eng4.choose("plugins", "Want any of these?", null, true, "sc"))
        check(
            "plugins -> layout next",
            r5.str("next") == "Send card layout: " +
                SetupChooseEngine.cardJson("layout", "Which layout?", false, null)
        )
        surface4.reply = j("""{"picked":"default","label":"Default"}""")
        val opts = Json.parseToJsonElement("""[{"id":"default","label":"Default"}]""")
        val r6 = j(eng4.choose("layout", "Which layout?", opts, false, "sc"))
        check(
            "layout -> tour next",
            r6.str("next") == "Send card tour: " +
                SetupChooseEngine.cardJson("tour", "Want a look around first?", false, null)
        )
    }

    // ------------------------------------------------ engine: fork + handoff + ladder
    run {
        val cards = FileSetupCardsStore(File(tmp, "cards-d"))
        val seed = setupCardsSeed("phone", "Radhe's phone", HandoffParts("MSG", "BUILD", "MACH"))
        val surface = FakeSurface(reply = j("""{"picked":"mind","label":"I have something in mind"}"""))
        val eng = engine(cards, surface, forkSeed = { seed })
        val r = j(eng.choose("fork", "Know what you'd like it to make?", null, false, "sf"))
        val handoff = r["handoff"] as? JsonObject
        check(
            "fork first pick -> handoff build plan",
            handoff?.str("message") == "MSG" && handoff?.str("plan") == "BUILD"
        )
        val payloadIds = surface.lastPayload!!.arr("options")!!
            .map { (it as JsonObject).str("id") }
        check(
            "fork payload = first-task rows + fixed rows",
            payloadIds == listOf("page", "script", "mind", "machine", "figure")
        )
        var saved = cards.readCards("sf")
        check(
            "fork state: fork_seen + plan_sent + fork_pick",
            saved.str("fork_seen") == "true" && saved.str("plan_sent") == "build" &&
                saved.str("fork_pick") == "mind"
        )
        surface.reply = j("""{"picked":"machine"}""")
        val r2 = j(eng.choose("fork", "Know what you'd like it to make?", null, false, "sf"))
        check(
            "fork plan badla -> handoff machine plan",
            (r2["handoff"] as? JsonObject)?.str("plan") == "MACH"
        )
        val r3 = j(eng.choose("fork", "Know what you'd like it to make?", null, false, "sf"))
        check("fork same plan -> no handoff again", !r3.containsKey("handoff"))

        surface.reply = j("""{"picked":"figure"}""")
        val r4 = j(eng.choose("fork", "Know what you'd like it to make?", null, false, "sf"))
        check("fork figure -> FIGURE next", r4.str("next") == SetupChooseEngine.FIGURE_NEXT)
    }

    run {
        // Skip ladder — seed khaali (koi handoff nahi)
        val cards = FileSetupCardsStore(File(tmp, "cards-e"))
        val surface = FakeSurface(reply = j("""{}"""))
        val eng = engine(cards, surface)
        val r = j(eng.choose("fork", "Know what you'd like it to make?", null, false, "sl"))
        check("ladder fork skip -> step 0", r.str("next") == SetupChooseEngine.SKIP_LADDER[0])
        val opts3 = Json.parseToJsonElement(
            """[{"id":"a","label":"A"},{"id":"b","label":"B"},{"id":"c","label":"C"}]"""
        )
        val r2 = j(eng.choose("question", "Pick a task", opts3, false, "sl"))
        check("ladder multi-task skip -> step 1", r2.str("next") == SetupChooseEngine.SKIP_LADDER[1])
        val opts1 = Json.parseToJsonElement("""[{"id":"a","label":"A"}]""")
        val r3 = j(eng.choose("question", "Pick a task", opts1, false, "sl"))
        check("ladder single-task skip -> step 2", r3.str("next") == SetupChooseEngine.SKIP_LADDER[2])
        val r4 = j(eng.choose("question", "Pick a task", opts1, false, "sl"))
        check("ladder stays at step 2", r4.str("next") == SetupChooseEngine.SKIP_LADDER[2])

        // machine_use band
        val r5 = j(eng.choose("machine_use", "What's this phone mainly for?", null, false, "sl"))
        check(
            "machine_use skip -> skipped next",
            r5.str("next") == SetupChooseEngine.MACHINE_USE_SKIPPED
        )
        val muIds = surface.lastPayload!!.arr("options")!!.map { (it as JsonObject).str("id") }
        check(
            "machine_use payload rows",
            muIds == listOf("work", "gaming", "school", "creative", "mix")
        )

        // typed: fork_seen ke baad task wala, pehle saada
        surface.reply = j("""{"said":"mujhe game banana hai"}""")
        val r6 = j(eng.choose("question", "Pick a task", opts1, false, "sl"))
        val card1 = SetupChooseEngine.cardJson(
            "question", "Pick a task", false, listOf(SetupOption("a", "A"))
        )
        check(
            "typed after fork_seen -> task resend",
            r6.str("next") == SetupChooseEngine.TYPED_TASK_NEXT.replace("{card}", card1)
        )
        val surface2 = FakeSurface(reply = j("""{"said":"kuch aur"}"""))
        val eng2 = engine(FileSetupCardsStore(File(tmp, "cards-f")), surface2)
        val r7 = j(eng2.choose("question", "Pick a task", opts1, false, "sx"))
        check(
            "typed before fork -> plain resend",
            r7.str("next") == SetupChooseEngine.TYPED_NEXT.replace("{card}", card1)
        )

        // submitted picked katar se bahar -> RESEND
        surface2.reply = j("""{"picked":"zzz","label":"Zed"}""")
        val r8 = j(eng2.choose("question", "Pick a task", opts1, false, "sx"))
        check(
            "submitted unknown pick -> RESEND",
            r8.str("next") == SetupChooseEngine.RESEND_NEXT.replace("{card}", card1)
        )
    }

    // ------------------------------------------------ SetupCardStore
    run {
        val store = SetupCardStore(timeoutMs = 5000)
        val deferred = async { store.showCard(j("""{"kind":"question"}""")) }
        delay(50)
        val pending = store.pendingCards.value.single()
        check("card store pending visible", pending.payload.str("kind") == "question")
        check("card store answer true", store.answer(pending.id, j("""{"picked":"a"}""")))
        check("card store reply delivered", deferred.await()?.str("picked") == "a")
        val deferred2 = async { store.showCard(j("""{"kind":"accent"}""")) }
        delay(50)
        val pending2 = store.pendingCards.value.single()
        store.dismiss(pending2.id)
        check("card store dismiss -> null reply", deferred2.await() == null)
    }

    // ------------------------------------------------ SetupState + cards stores (asal files)
    run {
        val dir = File(tmp, "state")
        val store = FileSetupStateStore(
            File(dir, ".setup-profile.json"),
            nowIso = { "2026-12-10T00:00:00Z" }
        )
        check("state: fresh has no file", !store.hasState() && store.readState() == SetupState.FRESH)
        val noWrite = store.recordFailedStart()
        check(
            "state: failed start without profile writes nothing",
            noWrite == SetupState.FRESH && !store.hasState()
        )
        store.ensureState()
        check("state: ensure creates fresh", store.hasState() && store.readState() == SetupState.FRESH)
        check("state: failed 1", store.recordFailedStart().failedStarts == 1)
        check("state: failed 2 intro unseen", store.recordFailedStart().let {
            it.failedStarts == 2 && it.intro == SetupState.INTRO_UNSEEN
        })
        val third = store.recordFailedStart()
        check(
            "state: failed 3 latches intro seen",
            third.failedStarts == 3 && third.intro == SetupState.INTRO_SEEN
        )
        check(
            "state: completed stamp",
            store.markCompleted().completedAt == "2026-12-10T00:00:00Z"
        )

        val seen = FakeSeenStore()
        val store2 = FileSetupStateStore(File(tmp, "state2/.setup-profile.json")) { "t" }
        check(
            "display state: no latch -> fresh",
            displaySetupState(store2, seen) == SetupState.FRESH
        )
        settleReturningUser(store2, seen) { false }
        check("settle: no history -> no latch", SETUP_INTRO_FLAG !in seen.seen)
        settleReturningUser(store2, seen) { true }
        check("settle: history -> latch", SETUP_INTRO_FLAG in seen.seen)
        check(
            "display state: latch -> intro seen",
            displaySetupState(store2, seen).intro == SetupState.INTRO_SEEN
        )

        val cardsDir = File(tmp, "cards-store")
        val cards = FileSetupCardsStore(cardsDir)
        check("cards: missing -> empty", cards.readCards("nope").isEmpty())
        cards.recordCards("s1", j("""{"a":1}"""))
        check("cards: round trip", cards.readCards("s1").str("a") == "1")
        File(cardsDir, "bad.json").writeText("{oops")
        check("cards: corrupt -> empty", cards.readCards("bad").isEmpty())
        val threw = try {
            cards.readCards("../evil")
            false
        } catch (e: IllegalArgumentException) {
            true
        }
        check("cards: path-y session id rejected", threw)
    }

    // ------------------------------------------------ onboarding hints
    run {
        check("mode default ask", profileBuildMode(j("""{}""")) == "ask")
        check(
            "mode off",
            profileBuildMode(j("""{"onboarding":{"profile_build":"off"}}""")) == "off"
        )
        check(
            "mode OFF trim/case",
            profileBuildMode(j("""{"onboarding":{"profile_build":" OFF "}}""")) == "off"
        )
        check(
            "mode other -> ask",
            profileBuildMode(j("""{"onboarding":{"profile_build":"later"}}""")) == "ask"
        )
        check("command telegram", setupCommand("telegram") == "/initiate_setup")
        check("command slack", setupCommand("slack") == "/hermes initiate-setup")
        check("command other", setupCommand("discord") == "/initiate-setup")

        val seen = FakeSeenStore()
        val cfg = j("""{}""")
        check(
            "first contact: history not empty -> null",
            firstContactTurnNote(cfg, seen, sessionHistoryEmpty = false,
                installHasPriorSessions = false, message = "hi") { true } == null
        )
        check(
            "first contact: setup header -> null",
            firstContactTurnNote(cfg, seen, sessionHistoryEmpty = true,
                installHasPriorSessions = false, message = "$SETUP_HEADER go") { true } == null
        )
        check(
            "first contact: handoff -> null",
            firstContactTurnNote(cfg, seen, sessionHistoryEmpty = true,
                installHasPriorSessions = false, message = "hi",
                setupHandoff = true) { true } == null
        )
        val offer = firstContactTurnNote(cfg, seen, sessionHistoryEmpty = true,
            installHasPriorSessions = false, message = "hi",
            command = "/initiate-setup") { true }
        check(
            "first contact: offer note + latch",
            offer != null && offer.contains("/initiate-setup") &&
                PROFILE_BUILD_FLAG in seen.seen
        )
        val second = firstContactTurnNote(cfg, seen, sessionHistoryEmpty = true,
            installHasPriorSessions = false, message = "hi") { true }
        check("first contact: already offered -> plain intro", second == PLAIN_INTRO_NOTE)
        val seen2 = FakeSeenStore()
        val directive = firstContactTurnNote(cfg, seen2, sessionHistoryEmpty = true,
            installHasPriorSessions = false, message = "hi") { false }
        check(
            "first contact: guest off -> profile directive",
            directive != null && directive != PLAIN_INTRO_NOTE &&
                !directive.contains("/initiate-setup")
        )
        val offCfg = j("""{"onboarding":{"profile_build":"off"}}""")
        val seen3 = FakeSeenStore()
        check(
            "first contact: mode off -> plain intro, no latch",
            firstContactTurnNote(offCfg, seen3, sessionHistoryEmpty = true,
                installHasPriorSessions = false, message = "hi") { true } == PLAIN_INTRO_NOTE &&
                PROFILE_BUILD_FLAG !in seen3.seen
        )
    }

    // ------------------------------------------------ SetupFlow: naam, fork, handoff, opening
    run {
        check("name ok", suggestedName("Radhe Solanki", "radhe") == "Radhe Solanki")
        check("name == login -> null", suggestedName("radhe", "radhe") == null)
        check("name system -> null", suggestedName("admin", "x") == null)
        check("name too short -> null", suggestedName("a", "x") == null)
        check("name with digit -> null", suggestedName("Radhe2", "x") == null)
        check("name all-lower -> null", suggestedName("radhe solanki", "x") == null)
        check("name upper ok", suggestedName("RADHE SOLANKI", "x") == "RADHE SOLANKI")
        check("name spaces collapse", suggestedName("  Radhe   Solanki ", "x") == "Radhe Solanki")

        val cards = j(
            """{"picks":{"connectors":["Gmail","Discord"]},
               "pick_ids":{"plugins":["blender"]},
               "plugin_tasks":{"art":{"label":"Make art","plugins":["blender"]}},
               "suggest":{"kind":"phone","spark":false}}"""
        )
        val ids = forkOptions(cards).map { (it as JsonObject).str("id") }
        check("fork options order", ids == listOf("brief", "art", "mind", "machine", "figure"))
        val machineLabel = forkOptions(cards)
            .map { it as JsonObject }
            .first { it.str("id") == "machine" }
            .str("label")
        check("fork machine label uses kind", machineLabel == "Help me set up this phone")
        val sparkCards = j(
            """{"picks":{},"pick_ids":{},"plugin_tasks":{},
               "suggest":{"kind":"phone","spark":true}}"""
        )
        val sparkIds = forkOptions(sparkCards).map { (it as JsonObject).str("id") }
        check(
            "fork spark -> apps row first-two me",
            sparkIds == listOf("apps", "page", "mind", "machine", "figure")
        )

        val template = File(
            "../../app-src/app/src/main/assets/optional-skills/productivity/" +
                "initiate-setup/templates/handoff.md"
        ).readText()
        val parts = parseHandoffTemplate(template, "phone", "Radhe's phone")
        check(
            "handoff build section exact",
            parts.build == "Keep the first pass small: I would like to see something done in a few minutes."
        )
        check(
            "handoff message section is the template's",
            parts.message.contains("the new chat's first user message")
        )
        check(
            "handoff machine substituted (their answer wala hissa asal ki tarah waisa hi)",
            parts.machine.contains("this phone") && !parts.machine.contains("<machine_kind>") &&
                !parts.machine.contains("<description>") &&
                parts.machine.contains("<their answer>")
        )

        // opening so far
        val history = listOf(
            SetupHistoryMessage(role = "assistant", content = SETUP_INTRO),
            SetupHistoryMessage(
                role = "assistant",
                toolCalls = listOf(
                    SetupHistoryCall("c1", "setup_choose", """{"kind":"question","question":"What should I call you?"}""")
                )
            ),
            SetupHistoryMessage(
                role = "tool",
                content = """{"outcome":"submitted","picked":"suggested","label":"Radhe Solanki"}""",
                toolCallId = "c1"
            )
        )
        val progress = openingSoFar(history)
        check(
            "opening progress: intro said + name reply",
            progress != null && SETUP_INTRO in progress.saidLines &&
                progress.replies.containsKey("name")
        )
        val derailed = openingSoFar(
            history + SetupHistoryMessage(
                role = "assistant",
                toolCalls = listOf(
                    SetupHistoryCall("c2", "setup_choose", """{"kind":"connectors","question":"Which of these do you use?"}""")
                )
            )
        )
        check("opening derailed by other card -> null", derailed == null)

        // play opening
        val saidLines = mutableListOf<String>()
        val askedKinds = mutableListOf<String>()
        val host = object : SetupPreludeHost {
            override fun say(line: String) {
                saidLines += line
            }

            override suspend fun askCard(card: JsonObject): JsonObject {
                askedKinds += card.str("kind") ?: "?"
                return if (card.str("kind") == "question") {
                    j("""{"outcome":"submitted","picked":"suggested","label":"Radhe Solanki"}""")
                } else {
                    j("""{"outcome":"submitted","picked":"ocean"}""")
                }
            }
        }
        playOpening(host, OpeningProgress(emptySet(), emptyMap()))
        check(
            "opening plays intro, greeting with name, accent card",
            saidLines == listOf(SETUP_INTRO, "Good to meet you, Radhe Solanki.") &&
                askedKinds == listOf("question", "accent")
        )
        val done = OpeningProgress(
            setOf(SETUP_INTRO),
            mapOf("name" to j("""{"outcome":"submitted","picked":"x"}"""),
                "accent" to j("""{"outcome":"submitted","picked":"ocean"}"""))
        )
        check("opening complete -> nothing asked", playOpening(host, done) == null)

        check(
            "prelude applies",
            initiateSetupPreludeApplies(true, setOf("setup_choose"), "$SETUP_HEADER go",
                OpeningProgress(emptySet(), emptyMap()))
        )
        check(
            "prelude not on non-gui",
            !initiateSetupPreludeApplies(false, setOf("setup_choose"), "$SETUP_HEADER go",
                OpeningProgress(emptySet(), emptyMap()))
        )
        check(
            "intro resends only while unseen",
            introResends("$SETUP_HEADER go", true, true, SetupState.INTRO_UNSEEN) &&
                !introResends("$SETUP_HEADER go", true, true, SetupState.INTRO_SEEN)
        )
    }

    // ------------------------------------------------ StartChat
    run {
        val cards = FileSetupCardsStore(File(tmp, "cards-start"))
        val toolNoGateway = StartChatTool({ null }, cards) { "SKILL" }
        val r0 = j(toolNoGateway.startChat("do it", null, null, "s1"))
        check(
            "start_chat no gateway -> rejected not retryable",
            r0.str("status") == "rejected" &&
                r0.str("reason") == "start_chat works only from a chat in the Hermes app." &&
                r0.str("retryable") == "false"
        )

        val gateway = FakeGateway()
        val tool = StartChatTool({ gateway }, cards) { "SKILLTEXT" }
        gateway.callerResult = StartChatCaller("s1", "default", isDesktop = false)
        val r1 = j(tool.startChat("do it", null, null, "s1"))
        check("start_chat non-desktop caller rejected", r1.str("status") == "rejected")

        gateway.callerResult = StartChatCaller("s1", "hermes-setup", isDesktop = true)
        val r2 = j(tool.startChat("  ", null, null, "s1"))
        check(
            "start_chat empty message",
            r2.str("reason") == "message is empty: pass the new chat's first message."
        )
        val r3 = j(tool.startChat("do it", null, "x".repeat(41), "s1"))
        check(
            "start_chat long title",
            r3.str("reason") == "title has 41 characters; the limit is 40."
        )
        gateway.profileError = StartChatProfileException("profile 'nope' does not exist")
        val r4 = j(tool.startChat("do it", "nope", null, "s1"))
        check(
            "start_chat unknown profile not retryable",
            r4.str("status") == "rejected" && r4.str("retryable") == "false" &&
                r4.str("reason") == "profile 'nope' does not exist"
        )
        gateway.profileError = null

        cards.recordCards(
            "s1",
            j(
                """{"picks":{"name":"Radhe","connectors":["Gmail"]},
                   "pick_ids":{"connectors":["gmail"],"plugins":["blender"]},
                   "plugin_tasks":{},"learned":["Radhe's phone"]}"""
            )
        )
        val r5 = j(tool.startChat("Make my brief", null, "Brief", "s1"))
        check(
            "start_chat started shape",
            r5.str("status") == "started" && r5.str("session_id") == "sess-1" &&
                r5.str("profile") == "hermes-setup" && r5.str("title") == "Brief" &&
                r5.str("message") == "Started 'Brief' in hermes-setup. Do not call start_chat again for this task."
        )
        val expectedFirst = "Make my brief\n\nWhat setup learned about me:\n" +
            "- Name: Radhe\n- Apps I picked: Gmail\n- Radhe's phone" +
            "\n\n[/first-task]\n\nSKILLTEXT\n\n```json\n" +
            "{\"connect\": [\"gmail\"], \"install\": [\"blender\"]}\n```"
        check("start_chat first message = task + learned + tail", gateway.submitted == expectedFirst)
        check(
            "start_chat same home -> no setup completed",
            gateway.completedCalls == 0 && gateway.seenHomes == listOf("hermes-setup") &&
                gateway.handoffMarked == listOf("sess-1")
        )

        gateway.homes["work"] = "work"
        val r6 = j(tool.startChat("Other task", "work", null, "s1"))
        check(
            "start_chat other profile -> setup completed",
            r6.str("status") == "started" && gateway.completedCalls == 1 &&
                r6.str("title") == null
        )

        gateway.submitError = StartChatRetryableException("gateway down")
        val r7 = j(tool.startChat("Boom task", null, null, "s1"))
        check(
            "start_chat submit fail -> session closed + retryable",
            r7.str("status") == "rejected" && r7.str("retryable") == "true" &&
                gateway.closedSessions.isNotEmpty()
        )
        gateway.submitError = null
        gateway.createError = StartChatRetryableException("cannot create")
        val r8 = j(tool.startChat("Boom task", null, null, "s1"))
        check(
            "start_chat create fail -> retryable",
            r8.str("status") == "rejected" && r8.str("retryable") == "true"
        )

        // non-setup caller: koi learned block nahi
        gateway.createError = null
        gateway.callerResult = StartChatCaller("s9", "default", isDesktop = true)
        tool.startChat("Plain task", null, null, "s9")
        check("start_chat non-setup first message plain", gateway.submitted == "Plain task")

        check("learned block empty cards", StartChatTool.setupLearnedBlock(JsonObject(emptyMap())) == "")
        val (connect, install) = StartChatTool.firstSteps(
            j(
                """{"pick_ids":{"connectors":["gmail"],"plugins":["blender"]},
                   "fork_pick":"art",
                   "plugin_tasks":{"art":{"plugins":["blender","krita"]}}}"""
            )
        )
        check(
            "first steps: connect + install dedupe with fork task",
            connect == listOf("gmail") && install == listOf("blender", "krita")
        )
    }

    // ------------------------------------------------ ShowTip + BuiltinTour + tool shapes
    run {
        DesktopUi.emitter = null
        val tip = ShowTipTool()
        val r0 = tip.execute("""{"text":"Tap here","selector":"chat.send","session_id":"s1"}""")
        check(
            "tip no emitter -> app-only error",
            errOf(r0) == "tip is only available in the Hermes app."
        )
        val r1 = tip.execute("""{"text":" ","selector":"chat.send"}""")
        check("tip empty text", errOf(r1) == "tip needs text — the one line the bubble says.")
        val r2 = tip.execute("""{"text":"Hi","selector":" "}""")
        check(
            "tip empty selector",
            errOf(r2) == "tip needs a selector to point at. Call tour(action='targets') for the parts you can point at."
        )
        val r3 = tip.execute("""{"text":"Hi","selector":"chat.send","side":"under"}""")
        check("tip bad side", errOf(r3) == "side must be one of: top, right, bottom, left.")

        var captured: Triple<String, String, JsonObject>? = null
        DesktopUi.emitter = DesktopUi.DesktopUiEmitter { sid, event, payload ->
            captured = Triple(sid, event, payload)
        }
        val r4 = j(
            tip.execute("""{"text":"Tap here","selector":"chat.send","title":"Send","side":"top","session_id":"s1"}""")
        )
        check(
            "tip success shape",
            r4.str("success") == "true" && r4.str("selector") == "chat.send"
        )
        check(
            "tip event routed",
            captured?.second == "tip.show" && captured?.third?.str("text") == "Tap here" &&
                captured?.third?.str("side") == "top"
        )
        DesktopUi.emitter = null
        check("tip available default on", ShowTipTool().isAvailable())
        check(
            "tip unavailable when setting off",
            !ShowTipTool { setting -> if (setting == "in_app_tips") false else null }.isAvailable()
        )

        check(
            "tour presets",
            BuiltinTour.QUICK.size == 4 && BuiltinTour.FULL.size == 7 &&
                BuiltinTour.steps("quick") == BuiltinTour.QUICK &&
                BuiltinTour.steps("bogus") == BuiltinTour.FULL &&
                BuiltinTour.steps(null) == BuiltinTour.FULL
        )
        check(
            "tour pick mapping",
            BuiltinTour.presetForTourPick("basics") == "quick" &&
                BuiltinTour.presetForTourPick("tour") == "full" &&
                BuiltinTour.presetForTourPick("none") == null &&
                BuiltinTour.presetForTourPick(null) == null
        )
        val stepJson = BuiltinTour.FULL.last().toJson()
        check(
            "tour closing step has no selector",
            !stepJson.containsKey("selector") && stepJson.str("title") == "That is the tour"
        )

        val chooseTool = SetupChooseTool(
            SetupChooseEngine(FileSetupCardsStore(File(tmp, "cards-shape")), { null })
        )
        check(
            "tool shapes: names + toolsets",
            chooseTool.name == "setup_choose" && chooseTool.toolsets == setOf(Toolsets.SETUP) &&
                chooseTool.needsSessionId &&
                ShowTipTool().toolsets == setOf(Toolsets.DESKTOP_UI) &&
                StartChatTool({ null }, FileSetupCardsStore(File(tmp, "cards-shape2"))) { null }
                    .toolsets == setOf(Toolsets.START_CHAT)
        )
        // schema JSON parse hota hai (kharab schema CI me tool ko gayab kar dega)
        val schemaOk = try {
            Json.parseToJsonElement(chooseTool.schemaJson)
            Json.parseToJsonElement(ShowTipTool().schemaJson)
            Json.parseToJsonElement(
                StartChatTool({ null }, FileSetupCardsStore(File(tmp, "cards-shape3"))) { null }.schemaJson
            )
            true
        } catch (e: Exception) {
            false
        }
        check("tool schemas parse", schemaOk)
    }

    println("RESULT passed=$passed failed=$failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}

private class FakeGateway : StartChatGateway {
    var callerResult: StartChatCaller? = null
    var homes = mutableMapOf<String, String>()
    var profileError: StartChatProfileException? = null
    var createError: StartChatRetryableException? = null
    var submitError: StartChatRetryableException? = null
    var submitted: String? = null
    var completedCalls = 0
    var seenHomes = mutableListOf<String>()
    var handoffMarked = mutableListOf<String>()
    var closedSessions = mutableListOf<String>()
    private var counter = 0

    override fun caller(sessionId: String): StartChatCaller? = callerResult

    override fun resolveProfileHome(profile: String): String {
        profileError?.let { throw it }
        return homes[profile] ?: throw StartChatProfileException("profile '$profile' does not exist")
    }

    override fun createSession(homeName: String, title: String?): String {
        createError?.let { throw it }
        counter++
        return "sess-$counter"
    }

    override fun markSetupHandoff(sessionId: String) {
        handoffMarked += sessionId
    }

    override fun submitFirstMessage(sessionId: String, text: String) {
        submitError?.let { throw it }
        submitted = text
    }

    override fun closeSession(sessionId: String) {
        closedSessions += sessionId
    }

    override fun markProfileBuildSeen(homeName: String) {
        seenHomes += homeName
    }

    override fun markSetupCompleted() {
        completedCalls++
    }
}
