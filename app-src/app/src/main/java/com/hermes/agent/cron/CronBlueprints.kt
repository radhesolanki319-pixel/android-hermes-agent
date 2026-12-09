package com.hermes.agent.cron

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.net.URLEncoder

/**
 * Cron blueprints + suggestions — PARITY_LIST §10: "Blueprints /
 * suggestions (taiyaar cron sujhaav — `cron/blueprint_*.py`,
 * `suggestion_*.py`)".
 *
 * Asal roop: `cron/blueprint_catalog.py` (AutomationBlueprint +
 * CATALOG + fill_blueprint + renderers) + `cron/suggestions.py`
 * (suggestion store) + `cron/suggestion_catalog.py` (curated
 * starters + seed). Users kabhi raw cron nahi likhte:
 * `schedule_template` recurrence tay karta hai; sirf insani hisse
 * (time, weekdays) slots hain. `fillBlueprint` validate karke
 * `CronStore.createJob` wali spec deta hai — doosra job engine
 * nahi hai.
 *
 * Android badlav (saaf likhe):
 * - Plugin blueprints (`cron/blueprint_plugins.py`) yaha nahi —
 *   Android me plugin Python code import nahi hota; sirf built-in
 *   CATALOG (16 entries, asal jaisi). `listBlueprints()` isiliye
 *   hamesha CATALOG lautata hai.
 * - `origin` spec me rehta hai (CronJob.origin), par
 *   `CronStore.createJob` ke paas origin param nahi hai — job
 *   banate waqt origin chhoot jata hai (documented; asal me origin
 *   dashboard/multiplex context hota hai).
 * - `deliver` asal jaisa pass hota hai; CronStore "origin"/platform
 *   values ko `local` par gira deta hai (CronJob.kt me pakka niyam).
 * - Suggestions file: `<profile-home>/cron/suggestions.json`
 *   (asal `<hermes-home>/cron/suggestions.json` jaisi, 0600 ki
 *   jagah app-private filesDir — wahi suraksha star).
 * - `classify_items.py` wala urgency classifier Android me nahi —
 *   `important-mail-monitor` catalog entry ka prompt wahi rehta hai
 *   (asal text), classifier ka zikr prompt me hi hai.
 * - Asal ki ek khaami waisi ki waisi port ki hai:
 *   `competitor-watch` ka `recurrence` default "monday" hai, jo
 *   WEEKDAY_PRESETS me nahi hai — defaults se fill karne par
 *   BlueprintFillError aata hai (asal me bhi wahi hota hai).
 */

class BlueprintFillError(message: String) : IllegalArgumentException(message)

data class BlueprintSlot(
    val name: String,
    val type: String,
    val label: String,
    val default: String? = null,
    val options: List<String> = emptyList(),
    val optional: Boolean = false,
    val help: String = "",
    val strict: Boolean = true
) {
    init {
        require(type in SLOT_TYPES) { "unknown slot type '$type' (slot $name)" }
    }

    companion object {
        val SLOT_TYPES = setOf("time", "enum", "text", "weekdays")
    }
}

data class AutomationBlueprint(
    val key: String,
    val title: String,
    val description: String,
    val category: String,
    val scheduleTemplate: String,
    val promptTemplate: String,
    val slots: List<BlueprintSlot> = emptyList(),
    val deliverDefault: String = "origin",
    val skills: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val plugin: String = ""
)

/** Taiyaar job ka spec — `CronStore.createJob` kwargs ka Kotlin roop. */
data class BlueprintJobSpec(
    val prompt: String,
    val schedule: String,
    val name: String,
    val deliver: String,
    val skills: List<String> = emptyList(),
    val origin: String? = null
)

/** Named weekday recurrences -> cron day-of-week field (asal WEEKDAY_PRESETS). */
val WEEKDAY_PRESETS: Map<String, String> = mapOf(
    "everyday" to "*",
    "weekdays" to "1-5",
    "weekends" to "0,6"
)

val DAY_TO_DOW: Map<String, String> = mapOf(
    "sunday" to "0", "monday" to "1", "tuesday" to "2", "wednesday" to "3",
    "thursday" to "4", "friday" to "5", "saturday" to "6"
)

private val TIME_RE = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$")
private val DELIVER_OPTIONS = listOf("origin", "local", "telegram", "discord", "email")

private fun timeSlot(default: String): BlueprintSlot =
    BlueprintSlot(name = "time", type = "time", label = "What time?", default = default, help = "24h local time, e.g. 08:00")

private fun deliverSlot(): BlueprintSlot =
    BlueprintSlot(
        name = "deliver", type = "enum", label = "Where to deliver?",
        default = "origin", options = DELIVER_OPTIONS, optional = false, strict = false,
        help = "origin = the chat you set this up from (or your configured home channel when created from the dashboard); local = save only, no message; or any connected platform name"
    )

private fun daySlot(default: String): BlueprintSlot =
    BlueprintSlot(name = "day", type = "enum", label = "Which day?", default = default, options = listOf("sunday", "monday", "friday", "saturday"))

private fun recurrenceSlot(default: String): BlueprintSlot =
    BlueprintSlot(name = "recurrence", type = "weekdays", label = "Repeat on", default = default, options = WEEKDAY_PRESETS.keys.toList())

/** Curated in-repo catalog — asal CATALOG (16 entries, akshar-ba-akshar). */
val BLUEPRINT_CATALOG: List<AutomationBlueprint> = listOf(
    AutomationBlueprint(
        key = "morning-brief",
        title = "Morning briefing",
        description = "A short daily briefing: today's calendar, weather, and anything urgent waiting on you.",
        category = "daily",
        scheduleTemplate = "{minute} {hour} * * *",
        promptTemplate = "Produce a concise morning briefing for the user: today's calendar events, the local weather, and any urgent items. When Gmail/Google Calendar are connected, follow the google-workspace skill's references/daily-brief.md procedure (exact day window, conflict detection, meeting prep, mail-to-meeting links). Keep it short and scannable. If no data sources are connected, give a brief good-morning with the date and offer to connect calendar/email.",
        slots = listOf(timeSlot("08:00"), deliverSlot()),
        skills = listOf("google-workspace"),
        tags = listOf("daily", "briefing")
    ),
    AutomationBlueprint(
        key = "important-mail",
        title = "Important-mail monitor",
        description = "Check your inbox periodically and ping you ONLY about mail that actually needs attention.",
        category = "email",
        scheduleTemplate = "*/{interval_min} * * * *",
        promptTemplate = "Check the user's inbox for new messages since the last run. Surface ONLY mail matching: {criteria}. Score candidates with the urgency classifier and deliver only what clears the bar; if nothing does, respond with [SILENT]. Requires a connected mail source; if none is configured, explain how to connect one and stop.",
        slots = listOf(
            BlueprintSlot(name = "interval_min", type = "enum", label = "How often?", default = "30", options = listOf("15", "30", "60"), help = "minutes between checks"),
            BlueprintSlot(name = "criteria", type = "text", label = "Only notify me if the mail…", default = "needs a reply today, is from my manager or family, or mentions a deadline"),
            deliverSlot()
        ),
        skills = listOf("email-inbox-triage"),
        tags = listOf("email", "monitor")
    ),
    AutomationBlueprint(
        key = "weekly-review",
        title = "Weekly review",
        description = "A weekly recap: what got done, what's still open, and what's coming up.",
        category = "weekly",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Run the weekly-review-planning skill's procedure for the user: review the completed week and coming 1-2 weeks across connected calendar, tasks, notes, and email; surface commitments, stalled projects, and waiting items; build a capacity-aware plan for next week. Recommendations and drafts only — no mutations without approval. Keep the output in the skill's seven-section shape.",
        slots = listOf(timeSlot("18:00"), daySlot("sunday"), deliverSlot()),
        skills = listOf("weekly-review-planning"),
        tags = listOf("weekly", "review")
    ),
    AutomationBlueprint(
        key = "workday-start",
        title = "Workday start reminder",
        description = "A weekday nudge with your agenda and top priorities.",
        category = "daily",
        scheduleTemplate = "{minute} {hour} * * 1-5",
        promptTemplate = "Give the user a brief weekday start-of-day nudge: today's calendar and the 1-3 highest-priority things to focus on, inferred from recent context and any task tools. Encouraging, short, one message.",
        slots = listOf(timeSlot("09:00"), deliverSlot()),
        tags = listOf("daily", "focus")
    ),
    AutomationBlueprint(
        key = "custom-reminder",
        title = "Custom reminder",
        description = "A recurring reminder in your own words, on your schedule.",
        category = "general",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Remind the user: {what}",
        slots = listOf(
            BlueprintSlot(name = "what", type = "text", label = "Remind me to…", default = "take a break and stretch"),
            timeSlot("14:00"),
            recurrenceSlot("everyday"),
            deliverSlot()
        ),
        tags = listOf("reminder")
    ),
    AutomationBlueprint(
        key = "evening-winddown",
        title = "Evening wind-down",
        description = "An end-of-day check-in: tomorrow's calendar at a glance and anything you should prep tonight.",
        category = "daily",
        scheduleTemplate = "{minute} {hour} * * *",
        promptTemplate = "Give the user a short evening wind-down: tomorrow's calendar, any early commitments to prep for, and one gentle nudge to wrap up loose ends from today. Keep it calm and brief — one message. If no calendar is connected, just offer a friendly sign-off and the weather for tomorrow.",
        slots = listOf(timeSlot("21:00"), deliverSlot()),
        tags = listOf("daily", "evening")
    ),
    AutomationBlueprint(
        key = "news-digest",
        title = "Topic news digest",
        description = "A recurring digest on a topic you care about — deduped against what was already sent, so only genuinely new items land.",
        category = "general",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Search the web for new and noteworthy items about: {topic}. Dedupe against what you sent in previous runs — only include genuinely new developments. Deliver a tight digest of at most {count} bullets, each one line with a link. If nothing new since last run, respond with [SILENT].",
        slots = listOf(
            BlueprintSlot(name = "topic", type = "text", label = "What topic?", default = "AI and technology", help = "a subject, product, person, or search phrase"),
            timeSlot("18:00"),
            recurrenceSlot("weekdays"),
            BlueprintSlot(name = "count", type = "enum", label = "How many bullets?", default = "5", options = listOf("3", "5", "8")),
            deliverSlot()
        ),
        tags = listOf("digest", "research")
    ),
    AutomationBlueprint(
        key = "bill-renewal-watch",
        title = "Bills & renewals reminder",
        description = "A heads-up before a recurring payment, subscription renewal, or due date — so nothing auto-charges by surprise.",
        category = "general",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Remind the user about an upcoming payment or renewal: {what}. Phrase it as an actionable heads-up (e.g. 'review or cancel before it renews'), not just a notification. One short message.",
        slots = listOf(
            BlueprintSlot(name = "what", type = "text", label = "What's due?", default = "my streaming subscription renews soon"),
            timeSlot("10:00"),
            recurrenceSlot("everyday"),
            deliverSlot()
        ),
        tags = listOf("reminder", "finance")
    ),
    AutomationBlueprint(
        key = "price-watch",
        title = "Price & availability watch",
        description = "Watch an exact product, flight, hotel, or listing and alert when your price or availability condition is met.",
        category = "general",
        scheduleTemplate = "0 */{interval_h} * * *",
        promptTemplate = "Load the product-price-monitor skill and run the tick for this watch: {item}. Alert condition: {condition}. Compare the normalized all-in price/availability against stored state, suppress duplicate alerts, and never overwrite last-known-good state with a failed fetch. If no condition is met, respond with [SILENT]. On the first run, execute the skill's setup phase first: pin the exact item, verify one live fetch, and write the watch contract state file.",
        slots = listOf(
            BlueprintSlot(name = "item", type = "text", label = "What exactly to watch?", default = "a product URL or exact flight/hotel/listing description", help = "URL or precise description — variant, dates, seller"),
            BlueprintSlot(name = "condition", type = "text", label = "Alert me when…", default = "the all-in price drops below my target", help = "threshold price (state the currency), availability, or terms change"),
            BlueprintSlot(name = "interval_h", type = "enum", label = "How often?", default = "6", options = listOf("1", "3", "6", "12", "24"), help = "hours between checks — be gentle with rate limits"),
            deliverSlot()
        ),
        skills = listOf("product-price-monitor"),
        tags = listOf("prices", "shopping", "travel", "monitor")
    ),
    AutomationBlueprint(
        key = "competitor-watch",
        title = "Competitor news watch",
        description = "Track named companies for material news — launches, pricing, funding, filings — with a cited digest.",
        category = "general",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Load the competitor-news-monitor skill and run the tick for this watch: companies {companies}; event categories {categories}. Collect incrementally from the last cutoff, deduplicate by underlying event, score materiality against the watch contract, and deliver a cited digest of material events only. If there are no material events, respond with [SILENT]. On the first run, execute the skill's setup phase first: freeze the watchlist, build source coverage, and write the watch contract state file.",
        slots = listOf(
            BlueprintSlot(name = "companies", type = "text", label = "Which companies?", default = "two or three competitors, by canonical name", help = "canonical names and domains; aliases help dedup"),
            BlueprintSlot(name = "categories", type = "text", label = "Which events matter?", default = "product launches, pricing changes, funding, partnerships, executive moves, incidents"),
            timeSlot("09:00"),
            recurrenceSlot("monday"),
            deliverSlot()
        ),
        skills = listOf("competitor-news-monitor"),
        tags = listOf("competitors", "news", "monitor", "research")
    ),
    AutomationBlueprint(
        key = "habit-checkin",
        title = "Habit check-in",
        description = "A recurring nudge to keep a habit on track and reflect on whether you did it.",
        category = "general",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Nudge the user about their habit: {habit}. Ask whether they did it today, keep it warm and non-judgmental, and offer a one-line word of encouragement. One short message.",
        slots = listOf(
            BlueprintSlot(name = "habit", type = "text", label = "Which habit?", default = "20 minutes of reading"),
            timeSlot("20:00"),
            recurrenceSlot("everyday"),
            deliverSlot()
        ),
        tags = listOf("habit", "wellbeing")
    ),
    AutomationBlueprint(
        key = "hydration-move",
        title = "Hydration & movement nudge",
        description = "A periodic nudge during the day to drink water, stand up, and stretch.",
        category = "general",
        scheduleTemplate = "0 {start_hour}-{end_hour}/{interval_hours} * * 1-5",
        promptTemplate = "Send the user a brief, friendly nudge to drink some water, stand up, and stretch for a moment. Vary the wording each time so it doesn't feel robotic. One short line.",
        slots = listOf(
            BlueprintSlot(name = "interval_hours", type = "enum", label = "How often?", default = "1", options = listOf("1", "2", "3"), help = "hours between nudges"),
            BlueprintSlot(name = "start_hour", type = "enum", label = "Start hour", default = "9", options = listOf("7", "8", "9", "10"), help = "first hour of the active window (24h)"),
            BlueprintSlot(name = "end_hour", type = "enum", label = "End hour", default = "17", options = listOf("16", "17", "18", "19"), help = "last hour of the active window (24h)"),
            deliverSlot()
        ),
        tags = listOf("wellbeing", "focus")
    ),
    AutomationBlueprint(
        key = "meal-plan",
        title = "Weekly meal plan",
        description = "A weekly meal plan plus a consolidated grocery list, tuned to your diet and how much time you have to cook.",
        category = "weekly",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Build the user a meal plan for the coming week: {meals} per day, suited to a {diet} diet and roughly {effort} cooking effort. Include a consolidated grocery list grouped by aisle. Keep blueprints simple and skimmable.",
        slots = listOf(
            BlueprintSlot(name = "diet", type = "enum", label = "Diet?", default = "no restrictions", options = listOf("no restrictions", "vegetarian", "vegan", "high-protein", "low-carb")),
            BlueprintSlot(name = "meals", type = "enum", label = "Meals per day?", default = "dinner only", options = listOf("dinner only", "lunch and dinner", "all three")),
            BlueprintSlot(name = "effort", type = "enum", label = "Cooking effort?", default = "quick", options = listOf("quick", "medium", "ambitious")),
            timeSlot("17:00"),
            daySlot("sunday"),
            deliverSlot()
        ),
        tags = listOf("weekly", "food")
    ),
    AutomationBlueprint(
        key = "learn-daily",
        title = "Daily learning drip",
        description = "One bite-sized lesson a day on a topic you want to learn, building progressively over time.",
        category = "daily",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Teach the user one bite-sized lesson about: {topic}. Build on earlier lessons so it progresses rather than repeating. Keep it to a couple of short paragraphs with one concrete example, and end with a single question to check understanding.",
        slots = listOf(
            BlueprintSlot(name = "topic", type = "text", label = "Learn about…", default = "Spanish vocabulary"),
            timeSlot("08:30"),
            recurrenceSlot("weekdays"),
            deliverSlot()
        ),
        tags = listOf("learning", "daily")
    ),
    AutomationBlueprint(
        key = "gratitude-journal",
        title = "Gratitude & reflection prompt",
        description = "A gentle evening prompt to reflect on the day and note what went well.",
        category = "general",
        scheduleTemplate = "{minute} {hour} * * {dow}",
        promptTemplate = "Send the user a short, warm reflection prompt for the end of the day — invite them to note one thing that went well, one thing they are grateful for, and one small win. If they reply, acknowledge it kindly. One message.",
        slots = listOf(
            timeSlot("21:30"),
            recurrenceSlot("everyday"),
            deliverSlot()
        ),
        tags = listOf("wellbeing", "reflection")
    ),
    AutomationBlueprint(
        key = "on-this-day",
        title = "On-this-day discovery",
        description = "A daily dose of curiosity: a notable historical event, fact, or word for the day.",
        category = "daily",
        scheduleTemplate = "{minute} {hour} * * *",
        promptTemplate = "Give the user one interesting '{flavor}' item for today — keep it short, surprising, and genuinely interesting. One or two sentences, no filler.",
        slots = listOf(
            BlueprintSlot(name = "flavor", type = "enum", label = "What kind?", default = "on this day in history", options = listOf("on this day in history", "word of the day", "science fact", "quote of the day")),
            timeSlot("07:30"),
            deliverSlot()
        ),
        tags = listOf("daily", "curiosity")
    )
)

private val CATALOG_BY_KEY: Map<String, AutomationBlueprint> =
    BLUEPRINT_CATALOG.associateBy { it.key }

/** Catalog — built-ins (asal `list_blueprints`, plugin hisse ke bina). */
fun listBlueprints(): List<AutomationBlueprint> = BLUEPRINT_CATALOG

/** Key se blueprint (asal `get_blueprint`). */
fun getBlueprint(key: String): AutomationBlueprint? = CATALOG_BY_KEY[key]

    // ------------------------------------------------------------------
    // Fill + validate (asal fill_blueprint / _resolve_schedule)
    // ------------------------------------------------------------------

    private fun slotByName(blueprint: AutomationBlueprint, name: String): BlueprintSlot? =
        blueprint.slots.firstOrNull { it.name == name }

    private fun slotDefault(blueprint: AutomationBlueprint, vararg names: String): String? {
        val slot = blueprint.slots.firstOrNull { it.name in names }
        return slot?.default
    }

    private fun resolveSchedule(blueprint: AutomationBlueprint, values: Map<String, String>): String {
        val template = blueprint.scheduleTemplate
        val freeSchedule = values["schedule"]?.takeIf { it.isNotBlank() }
        if (freeSchedule != null) return freeSchedule
        val repl = mutableMapOf<String, String>()
        if (template.contains("{minute}") || template.contains("{hour}")) {
            val timeVal = values["time"]?.trim()
                ?: throw BlueprintFillError("a time is required")
            val match = TIME_RE.matchEntire(timeVal)
                ?: throw BlueprintFillError("invalid time '$timeVal' — use HH:MM (24h)")
            repl["hour"] = match.groupValues[1].toInt().toString()
            repl["minute"] = match.groupValues[2].toInt().toString()
        }
        if (template.contains("{dow}")) {
            if ("recurrence" in values) {
                val preset = (values["recurrence"] ?: "everyday").lowercase()
                val dow = WEEKDAY_PRESETS[preset]
                    ?: throw BlueprintFillError(
                        "unknown recurrence '$preset' — one of ${WEEKDAY_PRESETS.keys.joinToString(", ")}"
                    )
                repl["dow"] = dow
            } else if ("day" in values) {
                val day = (values["day"] ?: "").lowercase()
                val dow = DAY_TO_DOW[day]
                    ?: throw BlueprintFillError("unknown day '$day'")
                repl["dow"] = dow
            } else {
                repl["dow"] = "*"
            }
        }
        if (template.contains("{interval_min}")) {
            val iv = (values["interval_min"] ?: "").trim()
            if (iv.isEmpty() || !iv.all { it.isDigit() } || iv.toInt() <= 0) {
                throw BlueprintFillError("invalid interval '$iv' — minutes as a positive integer")
            }
            repl["interval_min"] = iv
        }
        for (name in Regex("\\{(\\w+)\\}").findAll(template).map { it.groupValues[1] }) {
            if (name !in repl && name in values) repl[name] = values.getValue(name)
        }
        var out = template
        for ((key, value) in repl) out = out.replace("{$key}", value)
        val missing = Regex("\\{(\\w+)\\}").find(out)
        if (missing != null) {
            throw BlueprintFillError("schedule template missing value for ${missing.groupValues[1]}")
        }
        return out
    }

    /** Values validate karke `CronStore.createJob` wali spec banao (asal `fill_blueprint`). */
    fun fillBlueprint(
        blueprint: AutomationBlueprint,
        values: Map<String, String>,
        origin: String? = null
    ): BlueprintJobSpec {
        val known = blueprint.slots.map { it.name }.toSet()
        val unknown = (values.keys - known).sorted()
        if (unknown.isNotEmpty()) {
            throw BlueprintFillError(
                "unknown slot${if (unknown.size > 1) "s" else ""}: ${unknown.joinToString(", ")} — valid: ${blueprint.slots.joinToString(", ") { it.name }}"
            )
        }
        val resolved = mutableMapOf<String, String>()
        for (slot in blueprint.slots) {
            val raw = values[slot.name] ?: slot.default
            if (raw == null || raw.isEmpty()) {
                if (slot.optional) continue
                throw BlueprintFillError("missing required value: ${slot.name} (${slot.label})")
            }
            if (slot.type == "enum" && slot.strict && slot.options.isNotEmpty() && raw !in slot.options) {
                throw BlueprintFillError("${slot.name}='$raw' not allowed — one of ${slot.options.joinToString(", ")}")
            }
            resolved[slot.name] = raw
        }
        val schedule = resolveSchedule(blueprint, resolved)
        var prompt = blueprint.promptTemplate
        for ((key, value) in resolved) prompt = prompt.replace("{$key}", value)
        val missingPrompt = Regex("\\{(\\w+)\\}").find(prompt)
        if (missingPrompt != null) {
            throw BlueprintFillError("blueprint prompt missing value for ${missingPrompt.groupValues[1]}")
        }
        return BlueprintJobSpec(
            prompt = prompt,
            schedule = schedule,
            name = blueprint.title,
            deliver = resolved["deliver"] ?: blueprint.deliverDefault,
            skills = blueprint.skills,
            origin = origin
        )
    }

    // ------------------------------------------------------------------
    // Renderers (asal blueprint_form_schema / slash_command / deeplink /
    // _humanize_schedule / blueprint_catalog_entry)
    // ------------------------------------------------------------------

    fun blueprintFormSchema(blueprint: AutomationBlueprint): JsonObject =
        buildJsonObject {
            put("key", blueprint.key)
            put("title", blueprint.title)
            put("description", blueprint.description)
            put("category", blueprint.category)
            putJsonArray("tags") { for (tag in blueprint.tags) add(JsonPrimitive(tag)) }
            putJsonArray("fields") {
                for (slot in blueprint.slots) {
                    add(buildJsonObject {
                        put("name", slot.name)
                        put("type", slot.type)
                        put("label", slot.label)
                        slot.default?.let { put("default", it) } ?: put("default", JsonNull)
                        putJsonArray("options") { for (o in slot.options) add(JsonPrimitive(o)) }
                        put("optional", slot.optional)
                        put("strict", slot.strict)
                        put("help", slot.help)
                    })
                }
            }
        }

    fun blueprintSlashCommand(blueprint: AutomationBlueprint, values: Map<String, String> = emptyMap()): String {
        val parts = mutableListOf("/blueprint ${blueprint.key}")
        for (slot in blueprint.slots) {
            var value = values[slot.name] ?: slot.default ?: ""
            if (value.isEmpty()) {
                if (slot.optional) continue
                value = ""
            }
            var rendered = value
            if (slot.type == "text" || " " in rendered) {
                rendered = "\"" + rendered.replace("\"", "\\\"") + "\""
            }
            parts.add("${slot.name}=$rendered")
        }
        return parts.joinToString(" ")
    }

    fun blueprintDeeplink(blueprint: AutomationBlueprint, values: Map<String, String> = emptyMap()): String {
        val query = blueprint.slots.mapNotNull { slot ->
            val value = values[slot.name] ?: slot.default
            if (value.isNullOrEmpty()) null
            else slot.name to value
        }
        val qs = if (query.isEmpty()) "" else "?" + query.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "hermes://blueprint/${URLEncoder.encode(blueprint.key, "UTF-8")}$qs"
    }

    fun humanizeSchedule(blueprint: AutomationBlueprint): String {
        val template = blueprint.scheduleTemplate
        if (template.startsWith("*/")) {
            val every = slotDefault(blueprint, "interval_min")
                ?: template.split("/")[1].split(" ")[0]
            return "every $every minutes"
        }
        if (template.contains("{interval_hours}")) {
            val every = slotDefault(blueprint, "interval_hours") ?: "1"
            val scope = if ("* * 1-5" in template) "weekdays, " else ""
            return if (every == "1") "${scope}every hour" else "${scope}every $every hours"
        }
        val timeSlot = blueprint.slots.firstOrNull { it.type == "time" }
        val time = timeSlot?.default
        if ("* * 1-5" in template) {
            return if (time != null) "weekdays at $time" else "every weekday"
        }
        if (template.contains("{dow}")) {
            val scope = slotDefault(blueprint, "day", "recurrence") ?: ""
            if (scope.isNotEmpty() && time != null) return "$scope at $time"
            return if (time != null) "at $time" else "on a schedule"
        }
        return if (time != null) "daily at $time" else "on a schedule"
    }

    fun blueprintCatalogEntry(blueprint: AutomationBlueprint): JsonObject {
        val schema = blueprintFormSchema(blueprint)
        return buildJsonObject {
            for ((key, value) in schema) put(key, value)
            put("source", if (blueprint.plugin.isNotEmpty()) "plugin" else "builtin")
            put("plugin", blueprint.plugin.ifEmpty { null }?.let { JsonPrimitive(it) } ?: JsonNull)
            put("schedule", blueprint.scheduleTemplate)
            put("scheduleHuman", humanizeSchedule(blueprint))
            put("command", blueprintSlashCommand(blueprint))
            put("appUrl", blueprintDeeplink(blueprint))
        }
    }

/** Ek suggestion — taiyaar job spec jo user ek tap me accept/dismiss kare (asal `cron/suggestions.py`). */
data class CronSuggestion(
    val id: String,
    val title: String,
    val description: String,
    val source: String,
    val jobSpec: BlueprintJobSpec,
    val dedupKey: String,
    val status: String,
    val createdAt: Long
)

/**
 * Suggestion store — asal `cron/suggestions.py` ka port (JSON file,
 * atomic replace; `MAX_PENDING = 5`; dedup_key latch — ek baar decide
 * hua toh dobara offer nahi). Accept karne par caller `jobSpec` se
 * `CronStore.createJob` bulata hai — kuch auto-create nahi hota
 * (consent-first, asal niyam).
 */
class CronSuggestions(private val file: File) {
    companion object {
        const val MAX_PENDING = 5
        val VALID_SOURCES = setOf("catalog", "blueprint", "usage", "integration")
        const val STATUS_PENDING = "pending"
        const val STATUS_ACCEPTED = "accepted"
        const val STATUS_DISMISSED = "dismissed"
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    fun loadSuggestions(): List<CronSuggestion> {
        return try {
            if (!file.isFile) return emptyList()
            val obj = json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            val list = obj["suggestions"]?.jsonArray ?: return emptyList()
            list.mapNotNull { element ->
                try {
                    val o = element.jsonObject
                    val specObj = o["job_spec"]?.jsonObject ?: return@mapNotNull null
                    val skills = specObj["skills"]?.jsonArray
                        ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                        ?: emptyList()
                    CronSuggestion(
                        id = o["id"]?.jsonPrimitive?.content ?: return@mapNotNull null,
                        title = o["title"]?.jsonPrimitive?.content ?: "",
                        description = o["description"]?.jsonPrimitive?.content ?: "",
                        source = o["source"]?.jsonPrimitive?.content ?: "",
                        jobSpec = BlueprintJobSpec(
                            prompt = specObj["prompt"]?.jsonPrimitive?.content ?: "",
                            schedule = specObj["schedule"]?.jsonPrimitive?.content ?: "",
                            name = specObj["name"]?.jsonPrimitive?.content ?: "",
                            deliver = specObj["deliver"]?.jsonPrimitive?.content ?: "origin",
                            skills = skills
                        ),
                        dedupKey = o["dedup_key"]?.jsonPrimitive?.content ?: "",
                        status = o["status"]?.jsonPrimitive?.content ?: STATUS_PENDING,
                        createdAt = o["created_at"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                    )
                } catch (e: Exception) {
                    null
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun listPending(): List<CronSuggestion> =
        loadSuggestions().filter { it.status == STATUS_PENDING }

    fun addSuggestion(
        title: String,
        description: String,
        source: String,
        jobSpec: BlueprintJobSpec,
        dedupKey: String
    ): CronSuggestion? {
        require(source in VALID_SOURCES) { "unknown suggestion source: '$source'" }
        require(title.isNotBlank() && dedupKey.isNotBlank()) { "title and dedup_key are required" }
        synchronized(lock) {
            val suggestions = loadSuggestions().toMutableList()
            if (suggestions.any { it.dedupKey == dedupKey }) return null
            if (suggestions.count { it.status == STATUS_PENDING } >= MAX_PENDING) return null
            val record = CronSuggestion(
                id = java.util.UUID.randomUUID().toString().replace("-", "").take(12),
                title = title.trim(),
                description = description.trim(),
                source = source,
                jobSpec = jobSpec,
                dedupKey = dedupKey.trim(),
                status = STATUS_PENDING,
                createdAt = System.currentTimeMillis()
            )
            suggestions.add(record)
            saveRaw(suggestions)
            return record
        }
    }

    fun getSuggestion(ref: String): CronSuggestion? =
        loadSuggestions().firstOrNull { it.id == ref || it.dedupKey == ref }

    fun dismissSuggestion(ref: String): Boolean =
        setStatus(ref, STATUS_DISMISSED)

    /** Accept — status badlo aur job spec wapas do (caller job banata hai). */
    fun acceptSuggestion(ref: String): BlueprintJobSpec? {
        synchronized(lock) {
            val suggestions = loadSuggestions().toMutableList()
            val index = suggestions.indexOfFirst { it.id == ref || it.dedupKey == ref }
            if (index < 0) return null
            val record = suggestions[index]
            if (record.status != STATUS_PENDING) return record.jobSpec
            suggestions[index] = record.copy(status = STATUS_ACCEPTED)
            saveRaw(suggestions)
            return record.jobSpec
        }
    }

    /** Accepted/dismissed saaf karo — kitne hate, woh ginti. */
    fun clearResolved(): Int {
        synchronized(lock) {
            val suggestions = loadSuggestions()
            val kept = suggestions.filter { it.status == STATUS_PENDING }
            val removed = suggestions.size - kept.size
            if (removed > 0) saveRaw(kept)
            return removed
        }
    }

    private fun setStatus(ref: String, status: String): Boolean {
        synchronized(lock) {
            val suggestions = loadSuggestions().toMutableList()
            val index = suggestions.indexOfFirst { it.id == ref || it.dedupKey == ref }
            if (index < 0) return false
            suggestions[index] = suggestions[index].copy(status = status)
            saveRaw(suggestions)
            return true
        }
    }

    private fun saveRaw(suggestions: List<CronSuggestion>) {
        try {
            val obj = buildJsonObject {
                put("updated_at", System.currentTimeMillis())
                putJsonArray("suggestions") {
                    for (s in suggestions) {
                        add(buildJsonObject {
                            put("id", s.id)
                            put("title", s.title)
                            put("description", s.description)
                            put("source", s.source)
                            put("dedup_key", s.dedupKey)
                            put("status", s.status)
                            put("created_at", s.createdAt)
                            put("job_spec", buildJsonObject {
                                put("prompt", s.jobSpec.prompt)
                                put("schedule", s.jobSpec.schedule)
                                put("name", s.jobSpec.name)
                                put("deliver", s.jobSpec.deliver)
                                putJsonArray("skills") {
                                    for (skill in s.jobSpec.skills) add(JsonPrimitive(skill))
                                }
                            })
                        })
                    }
                }
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(JsonObject.serializer(), obj), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json.encodeToString(JsonObject.serializer(), obj), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            // Store best-effort hai — kharab file par load khaali deta hai.
        }
    }
}

/** Curated starter suggestions (asal `cron/suggestion_catalog.py` CATALOG). */
val SUGGESTION_CATALOG: List<Triple<String, String, BlueprintJobSpec>> = listOf(
    Triple(
        "catalog:daily-briefing",
        "Every morning at 8am, a short briefing: today's calendar, weather, and anything urgent waiting on you.",
        BlueprintJobSpec(
            prompt = "Produce a concise morning briefing for the user: today's calendar events, the local weather, and any urgent items (unread important email, due tasks). Keep it short and scannable. If you have no connected data sources, give a brief general good-morning with the date and offer to connect calendar/email.",
            schedule = "0 8 * * *",
            name = "Daily briefing",
            deliver = "origin"
        )
    ),
    Triple(
        "catalog:important-mail-monitor",
        "Check your inbox periodically and ping you ONLY about mail that actually needs attention — never the newsletters.",
        BlueprintJobSpec(
            prompt = "Check the user's inbox for new messages since the last run. For each candidate, judge urgency against this rule: surface only mail that needs a reply today, is from a manager/family member, or mentions a deadline. Pipe candidates through the urgency classifier (run `python3 -m cron.scripts.classify_items --threshold 7 --criteria ...` from the hermes-agent install — resolve the script path at run time, do not assume a fixed location) and deliver ONLY what it returns. If nothing clears the bar, respond with [SILENT] so the user is not pinged. Requires a connected mail source; if none is configured, explain how to connect one and then stop.",
            schedule = "every 30m",
            name = "Important-mail monitor",
            deliver = "origin"
        )
    ),
    Triple(
        "catalog:weekly-review",
        "Every Sunday evening, a recap of the week: what got done, what's still open, and what's coming up next week.",
        BlueprintJobSpec(
            prompt = "Produce a weekly review for the user: summarize what was accomplished this week, list still-open items, and preview next week's calendar. Pull from whatever sources are connected (calendar, task tools, recent conversations). Keep it tight.",
            schedule = "0 18 * * 0",
            name = "Weekly review",
            deliver = "origin"
        )
    ),
    Triple(
        "catalog:standup-reminder",
        "A weekday nudge at 9am with your day's agenda and top priorities, so you start focused.",
        BlueprintJobSpec(
            prompt = "Give the user a brief weekday start-of-day nudge: their calendar for today and the 1-3 highest-priority things to focus on, inferred from recent context and any task tools. Encouraging, short, one message.",
            schedule = "0 9 * * 1-5",
            name = "Workday start reminder",
            deliver = "origin"
        )
    )
)

/** Catalog starters ko pending suggestions me seed karo (asal `seed_catalog_suggestions`). */
fun seedCatalogSuggestions(
    suggestions: CronSuggestions,
    keys: List<String>? = null
): Int {
    var added = 0
    val titles = mapOf(
        "catalog:daily-briefing" to "Daily briefing",
        "catalog:important-mail-monitor" to "Important-mail monitor",
        "catalog:weekly-review" to "Weekly review",
        "catalog:standup-reminder" to "Workday start reminder"
    )
    for ((key, description, spec) in SUGGESTION_CATALOG) {
        if (keys != null && key !in keys) continue
        val record = suggestions.addSuggestion(
            title = titles[key] ?: spec.name,
            description = description,
            source = "catalog",
            jobSpec = spec,
            dedupKey = key
        )
        if (record != null) added++
    }
    return added
}

/**
 * `blueprint` tool — agent blueprints list kare, fill karke job banaye,
 * ya suggestions accept/dismiss kare.
 */
class CronBlueprintTool(
    private val store: CronStore,
    private val suggestions: CronSuggestions
) : ToolHandler {
    override val name: String = "blueprint"
    override val description: String =
        "Cron automation blueprints: list ready-made automations, fill one with " +
            "your values to create a cron job, or review suggested automations " +
            "(accept creates the job, dismiss never offers it again)."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "description": "list, get, fill, create, suggestions, suggest_accept, suggest_dismiss, suggest_seed"},
            "key": {"type": "string", "description": "Blueprint key (for get/fill/create) or suggestion id/dedup_key (for suggest_accept/suggest_dismiss)"},
            "values": {"type": "object", "description": "Slot values by name (for fill/create)"},
            "schedule": {"type": "string", "description": "Free-text schedule override (for fill/create)"}
          },
          "required": ["action"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.CRONJOB)

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }?.trim().orEmpty()
        return try {
            when (action) {
                "list" -> ToolJson.ok {
                    putJsonArray("blueprints") {
                        for (blueprint in listBlueprints()) {
                            add(blueprintCatalogEntry(blueprint))
                        }
                    }
                }
                "get" -> {
                    val key = with(ToolJson) { args.string("key") }.orEmpty()
                    val blueprint = getBlueprint(key)
                        ?: return ToolJson.error("blueprint nahi mila: $key")
                    ToolJson.ok { put("blueprint", blueprintCatalogEntry(blueprint)) }
                }
                "fill", "create" -> {
                    val key = with(ToolJson) { args.string("key") }.orEmpty()
                    val blueprint = getBlueprint(key)
                        ?: return ToolJson.error("blueprint nahi mila: $key")
                    val values = parseValues(args["values"])
                    val scheduleOverride = with(ToolJson) { args.string("schedule") }
                    val filledValues = if (scheduleOverride.isNullOrBlank()) values
                    else values + ("schedule" to scheduleOverride)
                    val spec = fillBlueprint(blueprint, filledValues)
                    if (action == "fill") {
                        return ToolJson.ok {
                            put("prompt", spec.prompt)
                            put("schedule", spec.schedule)
                            put("name", spec.name)
                            put("deliver", spec.deliver)
                            putJsonArray("skills") {
                                for (skill in spec.skills) add(JsonPrimitive(skill))
                            }
                        }
                    }
                    val job = store.createJob(
                        prompt = spec.prompt,
                        scheduleText = spec.schedule,
                        name = spec.name,
                        deliver = spec.deliver,
                        skills = spec.skills
                    )
                    ToolJson.ok {
                        put("created", true)
                        put("job_id", job.id)
                        put("job_name", job.name)
                        put("schedule", spec.schedule)
                    }
                }
                "suggestions" -> ToolJson.ok {
                    putJsonArray("pending") {
                        for (s in suggestions.listPending()) add(suggestionJson(s))
                    }
                }
                "suggest_accept" -> {
                    val ref = with(ToolJson) { args.string("key") }.orEmpty()
                    if (ref.isBlank()) return ToolJson.error("suggest_accept ke liye 'key' (suggestion id) chahiye")
                    val spec = suggestions.acceptSuggestion(ref)
                        ?: return ToolJson.error("suggestion nahi mili: $ref")
                    val job = store.createJob(
                        prompt = spec.prompt,
                        scheduleText = spec.schedule,
                        name = spec.name,
                        deliver = spec.deliver,
                        skills = spec.skills
                    )
                    ToolJson.ok {
                        put("created", true)
                        put("job_id", job.id)
                        put("job_name", job.name)
                    }
                }
                "suggest_dismiss" -> {
                    val ref = with(ToolJson) { args.string("key") }.orEmpty()
                    if (ref.isBlank()) return ToolJson.error("suggest_dismiss ke liye 'key' (suggestion id) chahiye")
                    val dismissed = suggestions.dismissSuggestion(ref)
                    ToolJson.ok { put("dismissed", dismissed) }
                }
                "suggest_seed" -> {
                    val added = seedCatalogSuggestions(suggestions)
                    ToolJson.ok {
                        put("seeded", added)
                        put("pending", suggestions.listPending().size)
                    }
                }
                else -> ToolJson.error("blueprint: unknown action '$action' (list/get/fill/create/suggestions/suggest_accept/suggest_dismiss/suggest_seed)")
            }
        } catch (e: BlueprintFillError) {
            ToolJson.error("blueprint: ${e.message}")
        } catch (e: Exception) {
            ToolJson.error("blueprint: ${e.message}")
        }
    }

    private fun parseValues(element: kotlinx.serialization.json.JsonElement?): Map<String, String> {
        if (element == null) return emptyMap()
        return try {
            element.jsonObject.mapValues { (_, value) ->
                runCatching { value.jsonPrimitive.content }.getOrDefault("")
            }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun suggestionJson(s: CronSuggestion) = buildJsonObject {
        put("id", s.id)
        put("title", s.title)
        put("description", s.description)
        put("source", s.source)
        put("dedup_key", s.dedupKey)
        put("status", s.status)
        put("job", buildJsonObject {
            put("prompt", s.jobSpec.prompt)
            put("schedule", s.jobSpec.schedule)
            put("name", s.jobSpec.name)
            put("deliver", s.jobSpec.deliver)
        })
    }
}
