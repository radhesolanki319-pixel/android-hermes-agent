package com.hermes.agent.cron

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException

/**
 * Tay-samay wala schedule — FINAL_PLAN Kadam 8 (cron ka badlav).
 *
 * Asal roop: `cron/jobs.py` ka `parse_schedule` + `compute_next_run`
 * (notes: HERMES_MAP §9). Teen kismein, hu-ba-hu wahi:
 * - [Once] — ek baar, ISO timestamp ya "in 30m" se.
 * - [Interval] — har N minute, "30m" / "every 2h" se.
 * - [CronExpr] — 5-field cron ("0 9 * * *") ya natural phrase
 *   ("every monday 9am", "weekdays at 9am") se.
 *
 * Android farak (jaanna zaroori):
 * - Python wala tick-loop har 60s chalta tha; yaha WorkManager ka
 *   tick kam se kam 15 minute par hai, aur beech ke waqt ke liye
 *   AlarmManager ka exact alarm hai (CronScheduler).
 * - Chhoota hua waqt dobara nahi chalaya jata: phone band/Doze raha
 *   toh chhoote hue occurrences skip hote hain, agla waqt `now` ke
 *   baad se nikalta hai. Python wala har-chhoota-run-pakadna phone
 *   par galat hota (ek din band phone 96 baar ek hi kaam chalata).
 * - Timezone: phone ka system timezone (user Asia/Kolkata) — asal
 *   me configured Hermes timezone hota tha, yaha wahi clock hai jo
 *   user dekhta hai.
 */
sealed class CronSchedule {
    abstract val kind: String
    abstract val display: String

    /** Ek baar — epoch millis me waqt. */
    data class Once(val runAtMillis: Long, override val display: String) : CronSchedule() {
        override val kind: String = "once"
    }

    /** Har N minute — ek baar chalne ke baad agla = pichla + N minute. */
    data class Interval(val minutes: Int, override val display: String) : CronSchedule() {
        override val kind: String = "interval"
    }

    /** 5-field cron expression — minute hour dom month dow. */
    data class CronExpr(val expr: String, override val display: String) : CronSchedule() {
        override val kind: String = "cron"
    }

    /**
     * Is schedule ka agla run — `afterMillis` ke BAAD wala.
     * [lastRunMillis] ho toh interval/cron usi se aage badhta hai
     * (asal `compute_next_run(schedule, last_run_at)`); na ho toh `now`.
     * Chhoota hua waqt skip: natija hamesha `now` ke baad hota hai.
     * Once ka agla run nahi hota (null) — ek baar chala toh khatm.
     */
    fun nextRunAfter(afterMillis: Long, lastRunMillis: Long?, nowMillis: Long): Long? {
        val now = nowMillis
        return when (this) {
            is Once -> null // Ek baar wala dobara nahi chalta.
            is Interval -> {
                // Aadhar: pichla run (na ho toh ab). Usme minute jodte
                // jao jab tak `now` se aage na nikle (chhoote skip).
                var base = lastRunMillis ?: afterMillis
                if (base < now) base = now
                var next = base + minutes * 60_000L
                // Agar aadhar purana hai (phone band tha) toh seedha
                // `now` ke baad wala slot lo — beech wale skip.
                if (next <= now) {
                    val missed = (now - base) / (minutes * 60_000L) + 1
                    next = base + missed * minutes * 60_000L
                }
                next
            }
            is CronExpr -> {
                val fields = CronFields.parse(expr)
                    ?: return null
                val base = lastRunMillis ?: afterMillis
                // Cron lattice `base` se aage badhta hai, par natija
                // `now` ke baad hona chahiye (chhoote skip).
                val start = maxOf(base, now)
                fields.nextAfter(start)
            }
        }
    }

    companion object {
        /** Schedule string se schedule banao — asal `parse_schedule` hu-ba-hu. */
        fun parse(text: String): CronSchedule {
            val original = text.trim()
            require(original.isNotEmpty()) { "Schedule khaali hai." }
            val lower = original.lowercase()

            // Natural day/time phrase → cron ("every monday 9am", ya
            // bina "every" ke "weekdays at 9am"); koi aur "every X" →
            // recurring interval.
            val isEvery = lower.startsWith("every ")
            val rest = if (isEvery) original.substring(6).trim() else lower
            naturalEveryToCron(rest)?.let { expr ->
                return CronExpr(expr, original)
            }
            if (isEvery) {
                val minutes = parseDuration(rest)
                return Interval(minutes, "every ${minutes}m")
            }

            // Cron expression (5-6 fields). Naam wale mahine/din
            // (JAN-DEC, MON-FRI) bhi chalte hain.
            val parts = original.split(Regex("\\s+"))
            if (parts.size >= 5 && parts.take(5).all { it.matches(Regex("^[A-Za-z0-9*,\\-/]+$")) }) {
                val expr = parts.take(5).joinToString(" ")
                CronFields.parse(expr)
                    ?: throw IllegalArgumentException("Galat cron expression '$original'.")
                return CronExpr(expr, original)
            }

            // ISO timestamp (T ho ya date jaisi shuruaat) → once.
            if ('T' in original || original.matches(Regex("^\\d{4}-\\d{2}-\\d{2}.*"))) {
                val dt = try {
                    LocalDateTime.parse(original)
                } catch (e: DateTimeParseException) {
                    try {
                        // Date-only ("2026-02-03") — aadhi raat (asal fromisoformat jaisa).
                        java.time.LocalDate.parse(original).atStartOfDay()
                    } catch (e2: DateTimeParseException) {
                        try {
                            ZonedDateTime.parse(original).toLocalDateTime()
                        } catch (e3: DateTimeParseException) {
                            throw IllegalArgumentException("Galat timestamp '$original': ${e.message}")
                        }
                    }
                }
                val millis = dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                return Once(millis, "once at ${dt.year}-${dt.monthValue.toString().padStart(2, '0')}-${dt.dayOfMonth.toString().padStart(2, '0')} ${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}")
            }

            // "in 30m" / "in 2h" — ek baar, itni der baad.
            if (lower.startsWith("in ")) {
                val minutes = try {
                    parseDuration(original.substring(3).trim())
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("Galat duration '${original.substring(3).trim()}' 'in ' ke baad. Jaise 'in 30m', 'in 2h'.")
                }
                val runAt = System.currentTimeMillis() + minutes * 60_000L
                return Once(runAt, "once in ${original.substring(3).trim()}")
            }

            // Bare duration ("30m") — RECURRING interval (asal contract).
            try {
                val minutes = parseDuration(original)
                return Interval(minutes, "every ${minutes}m")
            } catch (e: IllegalArgumentException) {
                // Neeche wali saaf galti.
            }

            throw IllegalArgumentException(
                "Galat schedule '$original'. Aise likho:\n" +
                    "  - Interval: '30m', 'every 30m', 'every 2h' (baar-baar)\n" +
                    "  - Ek baar der se: 'in 30m', 'in 2h'\n" +
                    "  - Hafte/din: 'every monday 9am', 'weekdays at 9am'\n" +
                    "  - Cron: '0 9 * * *'\n" +
                    "  - Timestamp: '2026-02-03T14:00:00' (ek baar us waqt)"
            )
        }

        /** "30m" → 30, "2h" → 120, "1d" → 1440, bare "hour" → 60. */
        fun parseDuration(s: String): Int {
            val text = s.trim().lowercase()
            val match = Regex("^(\\d*)\\s*(m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)$")
                .matchEntire(text)
                ?: throw IllegalArgumentException(
                    "Galat duration: '$s'. Jaise '30m', '2h', '1d', ya 'hour'."
                )
            val value = match.groupValues[1].ifEmpty { "1" }.toInt()
            val unit = match.groupValues[2][0]
            val multiplier = when (unit) {
                'm' -> 1
                'h' -> 60
                else -> 1440 // 'd'
            }
            return value * multiplier
        }

        private val weekdayToCronDow = mapOf(
            "sunday" to "0", "sun" to "0",
            "monday" to "1", "mon" to "1",
            "tuesday" to "2", "tue" to "2", "tues" to "2",
            "wednesday" to "3", "wed" to "3", "weds" to "3",
            "thursday" to "4", "thu" to "4", "thur" to "4", "thurs" to "4",
            "friday" to "5", "fri" to "5",
            "saturday" to "6", "sat" to "6"
        )

        private val dayspecToCronDow = mapOf(
            "day" to "*", "daily" to "*", "everyday" to "*",
            "weekday" to "1-5", "weekdays" to "1-5",
            "weekend" to "0,6", "weekends" to "0,6"
        )

        /** "9am" / "9:30am" / "14:00" / "7" / "noon" / "midnight" → (hour, minute). */
        fun parseClockTime(text: String): Pair<Int, Int>? {
            val t = text.trim().lowercase().replace(" ", "")
            if (t.isEmpty()) return null
            if (t == "noon" || t == "midday") return 12 to 0
            if (t == "midnight") return 0 to 0
            val match = Regex("^(\\d{1,2})(?::(\\d{2}))?(am|pm)?$").matchEntire(t) ?: return null
            var hour = match.groupValues[1].toInt()
            val minute = match.groupValues[2].ifEmpty { "0" }.toInt()
            val meridiem = match.groupValues[3]
            if (meridiem.isNotEmpty()) {
                if (hour !in 1..12) return null
                hour = hour % 12 + if (meridiem == "pm") 12 else 0
            }
            if (hour > 23 || minute > 59) return null
            return hour to minute
        }

        /**
         * "<when> [at] <time>" ("monday 9am", "weekday at 9am",
         * "monday, wednesday at 9am") → 5-field cron, ya null.
         */
        fun naturalEveryToCron(rest: String): String? {
            val tokens = rest.lowercase().replace(",", " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null
            var dow: String?
            var idx: Int
            dow = dayspecToCronDow[tokens[0]]
            if (dow != null) {
                idx = 1
            } else {
                val days = mutableListOf<String>()
                idx = tokens.size
                for (i in tokens.indices) {
                    val tok = tokens[i]
                    if (tok == "and") continue
                    val mapped = weekdayToCronDow[tok]
                    if (mapped == null) { idx = i; break }
                    if (mapped !in days) days.add(mapped)
                }
                if (days.isEmpty()) return null
                dow = days.joinToString(",")
            }
            var timeTokens = tokens.drop(idx)
            if (timeTokens.isNotEmpty() && timeTokens[0] == "at") timeTokens = timeTokens.drop(1)
            if (timeTokens.isEmpty()) return null
            val (hour, minute) = parseClockTime(timeTokens.joinToString(" ")) ?: return null
            return "$minute $hour * * $dow"
        }
    }
}

/**
 * 5-field cron (minute hour dom month dow) — parse + agla match.
 *
 * Field roop: `*`, list (`1,15`), range (`1-5`), step (`*\/15`, `1-30/5`),
 * naam (JAN-DEC, MON-SUN; SUN = 0, 7 bhi Sunday).
 * DOM/DOW niyam asal croniter jaisa: dono restricted hon toh **ya** (OR);
 * ek restricted ho toh wahi; koi restricted na ho toh har din.
 */
class CronFields private constructor(
    private val minutes: Set<Int>,
    private val hours: Set<Int>,
    private val daysOfMonth: Set<Int>,
    private val months: Set<Int>,
    private val daysOfWeek: Set<Int>,
    private val domRestricted: Boolean,
    private val dowRestricted: Boolean
) {
    companion object {
        private val MONTH_NAMES = mapOf(
            "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
            "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12
        )
        private val DOW_NAMES = mapOf(
            "sun" to 0, "mon" to 1, "tue" to 2, "wed" to 3,
            "thu" to 4, "fri" to 5, "sat" to 6
        )

        /** Galat field ho toh null (parse fail). */
        fun parse(expr: String): CronFields? {
            val parts = expr.trim().split(Regex("\\s+"))
            if (parts.size != 5) return null
            return try {
                val minutes = parseField(parts[0], 0, 59, null)
                val hours = parseField(parts[1], 0, 23, null)
                val dom = parseField(parts[2], 1, 31, null)
                val months = parseField(parts[3], 1, 12, MONTH_NAMES)
                val dow = parseField(parts[4], 0, 7, DOW_NAMES)
                    .map { if (it == 7) 0 else it }.toSet()
                CronFields(
                    minutes = minutes, hours = hours, daysOfMonth = dom,
                    months = months, daysOfWeek = dow,
                    domRestricted = parts[2] != "*",
                    dowRestricted = parts[4] != "*"
                )
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        private fun parseField(
            text: String, min: Int, max: Int, names: Map<String, Int>?
        ): Set<Int> {
            val out = mutableSetOf<Int>()
            for (piece in text.split(",")) {
                val stepSplit = piece.split("/")
                val rangePart = stepSplit[0]
                val step = if (stepSplit.size > 1) {
                    stepSplit[1].toIntOrNull()
                        ?: throw IllegalArgumentException("Galat step '${stepSplit[1]}'")
                } else 1
                require(step >= 1) { "Step kam se kam 1 hona chahiye." }
                val (lo, hi) = if (rangePart == "*") {
                    min to max
                } else if (rangePart.contains("-")) {
                    val bounds = rangePart.split("-")
                    require(bounds.size == 2) { "Galat range '$rangePart'." }
                    parseValue(bounds[0], names) to parseValue(bounds[1], names)
                } else {
                    val v = parseValue(rangePart, names)
                    v to v
                }
                require(lo in min..max && hi in min..max && lo <= hi) {
                    "Field '$text' seema ($min-$max) se bahar hai."
                }
                var v = lo
                while (v <= hi) {
                    out.add(v)
                    v += step
                }
            }
            return out
        }

        private fun parseValue(text: String, names: Map<String, Int>?): Int {
            names?.get(text.lowercase())?.let { return it }
            return text.toIntOrNull()
                ?: throw IllegalArgumentException("Galat field value '$text'.")
        }
    }

    /**
     * `afterMillis` ke BAAD wala pehla match (wall-clock, system zone).
     * Field-stepping: mahina na mile toh agle mahine ki 1 tarikh,
     * din na mile toh agla din, ghanta na mile toh agla ghanta,
     * minute na mile toh agla minute. Zyada se zyada ~5 saal aage
     * dekhta hai, uske baad null.
     */
    fun nextAfter(afterMillis: Long): Long? {
        val zone = ZoneId.systemDefault()
        var candidate = Instant.ofEpochMilli(afterMillis).atZone(zone)
            .plusMinutes(1).withSecond(0).withNano(0)
        // 5 saal ki seema — isse aage ka schedule matlab hi nahi.
        val limit = candidate.plusYears(5)
        while (!candidate.isAfter(limit)) {
            if (candidate.monthValue !in months) {
                candidate = candidate.plusMonths(1).withDayOfMonth(1)
                    .withHour(0).withMinute(0)
                continue
            }
            val domMatch = candidate.dayOfMonth in daysOfMonth
            // Java: MONDAY=1..SUNDAY=7 → cron 0=Sunday.
            val cronDow = candidate.dayOfWeek.value % 7
            val dowMatch = cronDow in daysOfWeek
            val dayMatches = when {
                domRestricted && dowRestricted -> domMatch || dowMatch
                domRestricted -> domMatch
                dowRestricted -> dowMatch
                else -> true
            }
            if (!dayMatches) {
                candidate = candidate.plusDays(1).withHour(0).withMinute(0)
                continue
            }
            if (candidate.hour !in hours) {
                candidate = candidate.plusHours(1).withMinute(0)
                continue
            }
            if (candidate.minute !in minutes) {
                candidate = candidate.plusMinutes(1)
                continue
            }
            return candidate.toInstant().toEpochMilli()
        }
        return null
    }
}
