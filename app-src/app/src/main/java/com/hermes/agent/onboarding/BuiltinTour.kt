package com.hermes.agent.onboarding

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * App ki apni built-in tour ki kadam-paribhashayein
 * (step definitions) — PARITY_LIST §6 (setup/tour/tip line).
 *
 * Asal duniya me built-in tour desktop app ki apni sampatti
 * hai: `gui_tour` tool sirf preset ka naam ("quick" / "full")
 * bhejta hai, kadam app ke paas hote hain (asal tour_tool.py
 * ka bridge vyavhaar; Android roop GuiTourTool me pehle se
 * hai). Is file me wahi kadam is app ki asal screenon ke
 * hisaab se hain — target woh pehchan (key) hai jise tour
 * chalane wala surface (DesktopPaneBridge wala wiring) asal
 * view se jodta hai.
 *
 * Kadam sirf un screenon/hisson ke hain jo app me asal me
 * hain: chat (ChatActivity), Settings — pehchan + provider /
 * model / key (PersonaSettingsActivity), Engine jaanch
 * (MainActivity) aur Scheduled jobs (CronJobsActivity).
 * Provider/model/key ka koi default yaha bhi nahi hai — tour
 * sirf jagah dikhata hai, kuch set nahi karta.
 */

/** Tour ka ek kadam: target pehchan + popover ka title/text/side. */
data class TourStep(
    val target: String?,
    val title: String,
    val text: String,
    val side: String? = null
) {
    /** gui_tour ke step wali JSON shakl (khaali patte nahi jate). */
    fun toJson(): JsonObject = buildJsonObject {
        if (target != null) put("selector", target)
        put("title", title)
        put("text", text)
        if (side != null) put("side", side)
    }
}

/** Built-in tour ke presets (asal gui_tour ke preset naam hu-ba-hu). */
object BuiltinTour {
    const val PRESET_QUICK: String = "quick"
    const val PRESET_FULL: String = "full"

    /** "quick" — chaar zaroori cheezein (GuiTourTool ke bayan jaisa). */
    val QUICK: List<TourStep> = listOf(
        TourStep(
            target = "chat.input",
            title = "Say it here",
            text = "Type what you want done. Hermes answers in this chat, and the " +
                "work happens on this phone.",
            side = "top"
        ),
        TourStep(
            target = "chat.send",
            title = "Send",
            text = "This sends your message. While Hermes is working you can keep " +
                "typing; nothing is lost.",
            side = "top"
        ),
        TourStep(
            target = "chat.settings",
            title = "Settings",
            text = "Your provider, model and key live in Settings. Nothing is preset: " +
                "Hermes uses only what you save there.",
            side = "bottom"
        ),
        TourStep(
            target = "chat.engine",
            title = "Engine check",
            text = "This shows whether the Hermes server inside the app is alive.",
            side = "bottom"
        )
    )

    /** "full" — quick ke chaar, phir baaki screenon ki pehchan. */
    val FULL: List<TourStep> = QUICK + listOf(
        TourStep(
            target = "settings.persona",
            title = "Who Hermes is",
            text = "In Settings you can also shape how Hermes talks and what it " +
                "remembers about you.",
            side = "bottom"
        ),
        TourStep(
            target = "engine.cron",
            title = "Scheduled jobs",
            text = "From the engine screen you can open scheduled jobs: things " +
                "Hermes should do at a set time, even when you are not chatting.",
            side = "bottom"
        ),
        TourStep(
            target = null,
            title = "That is the tour",
            text = "Ask Hermes to show you any part of the app whenever you like. " +
                "Now, let's build something.",
            side = null
        )
    )

    /** Preset ke kadam; agyaat preset par full (asal gui_tour ka default bhi full hai). */
    fun steps(preset: String?): List<TourStep> =
        if (preset == PRESET_QUICK) QUICK else FULL

    /**
     * Setup ke tour card ke jawab se gui_tour ka preset
     * (initiate-setup skill ka beat 4): "basics" → quick,
     * "tour" → full, "none" ya band (cancelled) → tour nahi.
     */
    fun presetForTourPick(picked: String?): String? = when (picked) {
        "basics" -> PRESET_QUICK
        "tour" -> PRESET_FULL
        else -> null
    }
}
