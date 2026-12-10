package com.hermes.agent.journey

import com.hermes.agent.agent.LearningGraphNode
import com.hermes.agent.agent.LearningGraphPayload
import com.hermes.agent.agent.LearningGraphRender
import com.hermes.agent.agent.LearningMutationResult
import com.hermes.agent.agent.LearningNodeDetail

/**
 * Journey / Insights — PARITY_LIST §11 "Journey / Insights".
 *
 * Asal roop: `hermes_cli/journey.py` (380 lines) + `agent/
 * insights.py` (589 lines) + `agent/learning_graph.py` (payload)
 * + `agent/learning_mutations.py` (list/delete/edit).
 *
 * Journey: seekha hua (skills + memories) timeline par —
 * payload [LearningGraphPayload] (native me pehle se hai:
 * `agent/LearningGraph.kt`). Nodes: memory ◆, skill ●.
 * Subcommands: list (id ke saath), delete (skill archive ya
 * memory delete), edit (content badlo). Timeline `--reveal`
 * 0..1 (0 = sabse purana, 1 = abhi tak) aur `--play` 42 frames
 * se banta hai (fps default 12).
 *
 * Insights: pichhle N din (default 30) ka usage report —
 * SessionDB se: sessions, tool calls, skill calls, message
 * stats. Sections: overview (totals/averages/cost), models,
 * platforms, tools, skills, activity (din/ghanta/streak),
 * top sessions (sabse lambi, sabse zyada messages/tokens/calls).
 *
 * Android roop: terminal Rich render ki jagah saada text /
 * in-app report hai (host `formatReport` ko screen par dikhata
 * hai). Session rows host SessionDao se deta hai — [SessionRow].
 * Edit me `$EDITOR` nahi khulta — host text editor (in-app)
 * deta hai. Cost estimate sirf tab jab pricing pata ho, warna
 * "unknown" — andha daava nahi.
 */

// ------------------------------------------------------------------
// Journey
// ------------------------------------------------------------------

/** Journey mutations ka seam — native `LearningMutations` ise bharta hai. */
interface JourneyMutations {
    suspend fun nodeDetail(nodeId: String): LearningNodeDetail
    suspend fun deleteNode(nodeId: String): LearningMutationResult
    suspend fun editNode(nodeId: String, content: String): LearningMutationResult
}

object Journey {
    /** Play animation frames — asal `_play`: 42 frames. */
    const val PLAY_FRAMES: Int = 42
    /** Play fps — asal default 12. */
    const val DEFAULT_FPS: Int = 12

    /** Reveal clamp — asal `_clamp(v, 0.0, 1.0)`. */
    fun clampReveal(v: Double): Double = v.coerceIn(0.0, 1.0)

    /** Nodes timestamp se sort karo — asal `_cmd_list`. */
    fun sortedNodes(payload: LearningGraphPayload): List<LearningGraphNode> =
        payload.nodes.sortedBy { it.timestamp ?: 0L }

    /** List line — asal: `[id]  ◆/● label  [date]`. */
    fun listLine(node: LearningGraphNode): String {
        val glyph = if (node.kind == "memory") "◆" else "●"
        val date = LearningGraphRender.formatDate(node.timestamp)
        return "${node.id}  $glyph ${node.label}  $date"
    }

    /** Reveal ke hisaab se kitne nodes dikhe — asal frame math. */
    fun visibleCount(payload: LearningGraphPayload, reveal: Double): Int {
        val r = clampReveal(reveal)
        val sorted = sortedNodes(payload)
        if (sorted.isEmpty()) return 0
        val count = (sorted.size * r).toInt().coerceIn(0, sorted.size)
        return if (r > 0.0 && count == 0) 1 else count
    }

    /** Play ke frame i (0..41) ka reveal — asal `_play` loop. */
    fun playReveal(frameIndex: Int, frames: Int = PLAY_FRAMES): Double {
        if (frames <= 1) return 1.0
        return (frameIndex.coerceIn(0, frames - 1)).toDouble() / (frames - 1)
    }

    /** Khaali journey ka sandesh — asal `_cmd_show`. */
    const val EMPTY_MESSAGE: String =
        "No learning yet — use Hermes a while and your learned skills and memories will start mapping out here."
}

// ------------------------------------------------------------------
// Insights
// ------------------------------------------------------------------

/** Insights ke liye ek session ki row — asal SessionDB query ka roop. */
data class SessionRow(
    val id: String,
    val model: String = "",
    val source: String? = null,
    val startedAt: Long? = null,
    val endedAt: Long? = null,
    val messageCount: Int = 0,
    val userMessages: Int = 0,
    val assistantMessages: Int = 0,
    val toolMessages: Int = 0,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val toolCallCount: Int = 0,
    val actualCostUsd: Double = 0.0,
    val billingProvider: String = "",
    val billingBaseUrl: String = "",
    /** Assistant rows ka `tool_calls` JSON (tool/skill ginati ke liye). */
    val toolCallsJson: String? = null,
    /** Gateway wali `tool_name` ginati (session, tool) -> count. */
    val toolNameCounts: Map<String, Int> = emptyMap()
)

/** Overview — asal `_compute_overview` ka return. */
data class InsightsOverview(
    val totalSessions: Int,
    val totalMessages: Int,
    val totalToolCalls: Int,
    val totalInputTokens: Int,
    val totalOutputTokens: Int,
    val totalCacheReadTokens: Int,
    val totalCacheWriteTokens: Int,
    val totalTokens: Int,
    val estimatedCost: Double,
    val actualCost: Double,
    val totalHours: Double,
    val avgSessionDurationSec: Double,
    val avgMessagesPerSession: Double,
    val avgTokensPerSession: Double,
    val userMessages: Int,
    val assistantMessages: Int,
    val toolMessages: Int,
    val dateRangeStart: Long?,
    val dateRangeEnd: Long?,
    val modelsWithPricing: List<String>,
    val modelsWithoutPricing: List<String>,
    val unknownCostSessions: Int,
    val includedCostSessions: Int
)

data class ModelBreakdown(
    val model: String, val sessions: Int, val inputTokens: Int, val outputTokens: Int,
    val totalTokens: Int, val cost: Double, val costStatus: String
)

data class PlatformBreakdown(val platform: String, val sessions: Int, val sharePct: Double)
data class ToolBreakdown(val toolName: String, val count: Int)
data class SkillBreakdown(val skill: String, val viewCount: Int, val manageCount: Int, val lastUsedAt: Long?)
data class ActivityPatterns(
    val byDay: List<Pair<String, Int>>,
    val byHour: List<Pair<Int, Int>>,
    val busiestDay: Pair<String, Int>,
    val busiestHour: Pair<Int, Int>,
    val activeDays: Int,
    val maxStreak: Int
)
data class TopSession(val label: String, val sessionId: String, val value: String, val date: String)

/** Poori insights report — asal `generate()` ka return dict. */
data class InsightsReport(
    val days: Int,
    val sourceFilter: String?,
    val empty: Boolean,
    val generatedAtSec: Long,
    val overview: InsightsOverview?,
    val models: List<ModelBreakdown>,
    val platforms: List<PlatformBreakdown>,
    val tools: List<ToolBreakdown>,
    val skills: List<SkillBreakdown>,
    val activity: ActivityPatterns?,
    val topSessions: List<TopSession>
)

/** Cost pricing ka seam — host model pricing deta hai (na ho to unknown). */
interface InsightsPricing {
    /** (estimatedCost, status) — status "known" / "included" / "unknown". */
    fun estimateCost(model: String, billingProvider: String, billingBaseUrl: String, inputTokens: Int, outputTokens: Int): Pair<Double, String>
    fun hasKnownPricing(model: String, billingProvider: String, billingBaseUrl: String): Boolean
}

/** Koi pricing nahi — sab "unknown", cost 0. */
object NoInsightsPricing : InsightsPricing {
    override fun estimateCost(model: String, billingProvider: String, billingBaseUrl: String, inputTokens: Int, outputTokens: Int): Pair<Double, String> = Pair(0.0, "unknown")
    override fun hasKnownPricing(model: String, billingProvider: String, billingBaseUrl: String): Boolean = false
}

/** Insights engine — asal `InsightsEngine` (SessionDB ki jagah [SessionRow] list). */
class InsightsEngine(
    private val pricing: InsightsPricing = NoInsightsPricing,
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    /** Poori report banao — asal `generate(days, source)`. */
    fun generate(days: Int = 30, source: String? = null, sessions: List<SessionRow>): InsightsReport {
        val cutoff = clockSec() - days * 86400L
        val filtered = sessions.filter { (it.startedAt ?: 0L) >= cutoff && (source == null || it.source == source) }
        if (filtered.isEmpty()) {
            return InsightsReport(
                days = days, sourceFilter = source, empty = true, generatedAtSec = clockSec(),
                overview = null, models = emptyList(), platforms = emptyList(),
                tools = emptyList(), skills = emptyList(), activity = null, topSessions = emptyList()
            )
        }
        val overview = computeOverview(filtered)
        return InsightsReport(
            days = days, sourceFilter = source, empty = false, generatedAtSec = clockSec(),
            overview = overview,
            models = computeModelBreakdown(filtered),
            platforms = computePlatformBreakdown(filtered),
            tools = computeToolBreakdown(filtered),
            skills = computeSkillBreakdown(filtered),
            activity = computeActivityPatterns(filtered),
            topSessions = computeTopSessions(filtered)
        )
    }

    /** Sirf tools + skills — asal `get_usage_breakdown`. */
    fun getUsageBreakdown(days: Int = 30, source: String? = null, sessions: List<SessionRow>): Pair<List<ToolBreakdown>, List<SkillBreakdown>> {
        val cutoff = clockSec() - days * 86400L
        val filtered = sessions.filter { (it.startedAt ?: 0L) >= cutoff && (source == null || it.source == source) }
        return Pair(computeToolBreakdown(filtered), computeSkillBreakdown(filtered))
    }

    fun computeOverview(sessions: List<SessionRow>): InsightsOverview {
        val totalInput = sessions.sumOf { it.inputTokens }
        val totalOutput = sessions.sumOf { it.outputTokens }
        val totalCacheRead = sessions.sumOf { it.cacheReadTokens }
        val totalCacheWrite = sessions.sumOf { it.cacheWriteTokens }
        val totalTokens = totalInput + totalOutput + totalCacheRead + totalCacheWrite
        val totalToolCalls = sessions.sumOf { it.toolCallCount }
        val totalMessages = sessions.sumOf { it.messageCount }
        var estimated = 0.0
        var actual = 0.0
        val withPricing = sortedSetOf<String>()
        val withoutPricing = sortedSetOf<String>()
        var unknown = 0
        var included = 0
        for (s in sessions) {
            val (est, status) = pricing.estimateCost(s.model, s.billingProvider, s.billingBaseUrl, s.inputTokens, s.outputTokens)
            estimated += est
            actual += s.actualCostUsd
            if (status == "unknown") unknown++ else if (status == "included") included++
            val short = shortModel(s.model)
            if (pricing.hasKnownPricing(s.model, s.billingProvider, s.billingBaseUrl)) withPricing.add(short)
            else withoutPricing.add(short)
        }
        val durations = sessions.mapNotNull { s ->
            val a = s.startedAt; val b = s.endedAt
            if (a != null && b != null && b > a) (b - a).toDouble() else null
        }
        val started = sessions.mapNotNull { it.startedAt }
        val n = sessions.size
        return InsightsOverview(
            totalSessions = n, totalMessages = totalMessages, totalToolCalls = totalToolCalls,
            totalInputTokens = totalInput, totalOutputTokens = totalOutput,
            totalCacheReadTokens = totalCacheRead, totalCacheWriteTokens = totalCacheWrite,
            totalTokens = totalTokens, estimatedCost = estimated, actualCost = actual,
            totalHours = if (durations.isNotEmpty()) durations.sum() / 3600.0 else 0.0,
            avgSessionDurationSec = if (durations.isNotEmpty()) durations.average() else 0.0,
            avgMessagesPerSession = if (n > 0) totalMessages.toDouble() / n else 0.0,
            avgTokensPerSession = if (n > 0) totalTokens.toDouble() / n else 0.0,
            userMessages = sessions.sumOf { it.userMessages },
            assistantMessages = sessions.sumOf { it.assistantMessages },
            toolMessages = sessions.sumOf { it.toolMessages },
            dateRangeStart = started.minOrNull(), dateRangeEnd = started.maxOrNull(),
            modelsWithPricing = withPricing.toList(), modelsWithoutPricing = withoutPricing.toList(),
            unknownCostSessions = unknown, includedCostSessions = included
        )
    }

    fun computeModelBreakdown(sessions: List<SessionRow>): List<ModelBreakdown> {
        val byModel = sessions.groupBy { it.model.ifBlank { "(unknown)" } }
        return byModel.map { (model, rows) ->
            val input = rows.sumOf { it.inputTokens }
            val output = rows.sumOf { it.outputTokens }
            val (cost, status) = pricing.estimateCost(
                model, rows.first().billingProvider, rows.first().billingBaseUrl, input, output
            )
            ModelBreakdown(model, rows.size, input, output, input + output, cost, status)
        }.sortedByDescending { it.totalTokens }
    }

    fun computePlatformBreakdown(sessions: List<SessionRow>): List<PlatformBreakdown> {
        val total = sessions.size.toDouble()
        return sessions.groupBy { it.source ?: "cli" }
            .map { (platform, rows) ->
                PlatformBreakdown(platform, rows.size, if (total > 0) rows.size / total * 100.0 else 0.0)
            }.sortedByDescending { it.sessions }
    }

    /**
     * Tool ginati — asal `_get_tool_usage`: gateway `tool_name` aur
     * assistant `tool_calls` JSON — dono views PER SESSION max se
     * milaye jate hain (ek hi call do baar na gine).
     */
    fun computeToolBreakdown(sessions: List<SessionRow>): List<ToolBreakdown> {
        val counts = mutableMapOf<String, Int>()
        for (s in sessions) {
            // Sahi hisaab: gateway counts aur JSON counts ka per-tool max.
            val jsonCounts = mutableMapOf<String, Int>()
            for (name in extractToolNames(s.toolCallsJson)) {
                jsonCounts[name] = jsonCounts.getOrDefault(name, 0) + 1
            }
            for ((tool, count) in s.toolNameCounts) {
                jsonCounts[tool] = maxOf(jsonCounts.getOrDefault(tool, 0), count)
            }
            for ((tool, count) in jsonCounts) {
                counts[tool] = counts.getOrDefault(tool, 0) + count
            }
        }
        return counts.entries.sortedByDescending { it.value }
            .map { ToolBreakdown(it.key, it.value) }
    }

    /** Skill ginati — asal `_get_skill_usage` (skill_view/skill_manage). */
    fun computeSkillBreakdown(sessions: List<SessionRow>): List<SkillBreakdown> {
        val bySkill = mutableMapOf<String, SkillBreakdown>()
        for (s in sessions) {
            for ((toolName, skillName, ts) in extractSkillCalls(s.toolCallsJson, s.startedAt)) {
                val cur = bySkill[skillName]
                val view = (cur?.viewCount ?: 0) + if (toolName == "skill_view") 1 else 0
                val manage = (cur?.manageCount ?: 0) + if (toolName == "skill_manage") 1 else 0
                val last = maxOf(cur?.lastUsedAt ?: 0L, ts ?: 0L).takeIf { it > 0L }
                bySkill[skillName] = SkillBreakdown(skillName, view, manage, last)
            }
        }
        return bySkill.values.sortedByDescending { it.viewCount + it.manageCount }
    }

    /** Activity — asal `_compute_activity_patterns` (din/ghanta/streak). */
    fun computeActivityPatterns(sessions: List<SessionRow>): ActivityPatterns {
        val dayCounts = IntArray(7)
        val hourCounts = IntArray(24)
        val daily = mutableMapOf<String, Int>()
        for (s in sessions) {
            val ts = s.startedAt ?: continue
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = ts * 1000
            // Calendar: Sunday=1..Saturday=7; asal Mon=0..Sun=6.
            val weekday = (cal.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7
            dayCounts[weekday]++
            hourCounts[cal.get(java.util.Calendar.HOUR_OF_DAY)]++
            val day = "%04d-%02d-%02d".format(
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH)
            )
            daily[day] = daily.getOrDefault(day, 0) + 1
        }
        val dayNames = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val byDay = dayNames.mapIndexed { i, name -> name to dayCounts[i] }
        val byHour = (0..23).map { it to hourCounts[it] }
        var maxStreak = 0
        if (daily.isNotEmpty()) {
            val dates = daily.keys.sorted()
            var current = 1
            maxStreak = 1
            for (i in 1 until dates.size) {
                current = if (isNextDay(dates[i - 1], dates[i])) current + 1 else 1
                maxStreak = maxOf(maxStreak, current)
            }
        }
        return ActivityPatterns(
            byDay = byDay, byHour = byHour,
            busiestDay = byDay.maxByOrNull { it.second } ?: ("Mon" to 0),
            busiestHour = byHour.maxByOrNull { it.second } ?: (0 to 0),
            activeDays = daily.size, maxStreak = maxStreak
        )
    }

    /** Top sessions — asal `_compute_top_sessions`. */
    fun computeTopSessions(sessions: List<SessionRow>): List<TopSession> {
        val top = mutableListOf<TopSession>()
        val timed = sessions.filter { it.startedAt != null && it.endedAt != null && it.endedAt!! > it.startedAt!! }
        if (timed.isNotEmpty()) {
            val longest = timed.maxByOrNull { it.endedAt!! - it.startedAt!! }!!
            top.add(
                TopSession(
                    "Longest session", longest.id.take(16),
                    formatDurationCompact(longest.endedAt!! - longest.startedAt!!),
                    dayLabel(longest.startedAt)
                )
            )
        }
        val metrics = listOf(
            Triple("Most messages", { s: SessionRow -> s.messageCount }, "%d msgs"),
            Triple("Most tokens", { s: SessionRow -> s.inputTokens + s.outputTokens }, "%,d tokens"),
            Triple("Most tool calls", { s: SessionRow -> s.toolCallCount }, "%d calls")
        )
        for ((label, metric, fmt) in metrics) {
            val best = sessions.maxByOrNull { metric(it) } ?: continue
            val value = metric(best)
            if (value > 0) {
                top.add(
                    TopSession(
                        label, best.id.take(16),
                        String.format(fmt, value), dayLabel(best.startedAt)
                    )
                )
            }
        }
        return top
    }

    /** `tool_calls` JSON se tool naam nikalo (asal `_iter_functions`). */
    fun extractToolNames(toolCallsJson: String?): List<String> {
        if (toolCallsJson.isNullOrBlank()) return emptyList()
        return Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").findAll(toolCallsJson)
            .map { it.groupValues[1] }.filter { it.isNotBlank() }.toList()
    }

    /** skill_view/skill_manage calls se (tool, skill, ts) nikalo. */
    fun extractSkillCalls(toolCallsJson: String?, timestamp: Long?): List<Triple<String, String, Long?>> {
        if (toolCallsJson.isNullOrBlank()) return emptyList()
        // Arguments JSON string ke andar escaped hota hai (\"name\"):
        // pehle unescape karo, warna skill naam ka regex backslash
        // par atak jata hai. Asal code json.loads do baar karta hai.
        val json = toolCallsJson.replace("\\\"", "\"")
        val out = mutableListOf<Triple<String, String, Long?>>()
        // Har {"name": "skill_view"|"skill_manage", "arguments": "{...\"name\": \"x\"...}"} block.
        val callRe = Regex("\\{[^}]*\"name\"\\s*:\\s*\"(skill_view|skill_manage)\"[^}]*\\}")
        for (m in callRe.findAll(json)) {
            val block = m.value
            val skill = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").findAll(block)
                .map { it.groupValues[1] }.firstOrNull { it != "skill_view" && it != "skill_manage" }
                ?: continue
            out.add(Triple(m.groupValues[1], skill, timestamp))
        }
        return out
    }

    /** Model ka chhota naam — asal `_short_model`. */
    fun shortModel(model: String?): String {
        val m = model?.trim().orEmpty()
        if (m.isEmpty()) return "(unknown)"
        return m.substringAfterLast('/').substringAfterLast(':')
    }

    /** Din label — asal `_day` (YYYY-MM-DD). */
    fun dayLabel(tsSec: Long?): String {
        if (tsSec == null) return "unknown"
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = tsSec * 1000
        return "%04d-%02d-%02d".format(
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH)
        )
    }

    /** Duration compact — asal `format_duration_compact` jaisa ("2h 15m"). */
    fun formatDurationCompact(seconds: Long): String {
        if (seconds < 60) return "${seconds}s"
        val mins = seconds / 60
        if (mins < 60) return "${mins}m"
        val hours = mins / 60
        val remMins = mins % 60
        return if (remMins == 0L) "${hours}h" else "${hours}h ${remMins}m"
    }

    /** Bar chart — asal `_bar_chart(values, max_width=20)`. */
    fun barChart(values: List<Int>, maxWidth: Int = 20): List<String> {
        val max = values.maxOrNull() ?: 0
        if (max <= 0) return values.map { "" }
        return values.map { v ->
            val width = (v.toDouble() / max * maxWidth).toInt().coerceAtLeast(if (v > 0) 1 else 0)
            "█".repeat(width)
        }
    }

    /** Cost format — asal `_fmt_est_cost`. */
    fun formatEstCost(cost: Double): String {
        if (cost == 0.0) return "$0.00"
        if (cost < 0.01) return "$%.4f".format(cost)
        return "$%.2f".format(cost)
    }

    private fun isNextDay(prev: String, cur: String): Boolean {
        // YYYY-MM-DD strings — agla din hai ya nahi (epoch se ginna sahi rahega).
        return try {
            val p = prev.split("-").map { it.toInt() }
            val c = cur.split("-").map { it.toInt() }
            val cal = java.util.Calendar.getInstance()
            cal.set(p[0], p[1] - 1, p[2], 0, 0, 0)
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
            cal.get(java.util.Calendar.YEAR) == c[0] &&
                cal.get(java.util.Calendar.MONTH) + 1 == c[1] &&
                cal.get(java.util.Calendar.DAY_OF_MONTH) == c[2]
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Report ko saada text me banao — asal `format_terminal` ka
     * Android roop (Rich table ki jagah lines; host screen par dikhata hai).
     */
    fun formatReport(report: InsightsReport): String {
        val lines = mutableListOf<String>()
        lines.add("Insights — pichhle ${report.days} din")
        val o = report.overview
        if (report.empty || o == null) {
            lines.add("Is dauraan koi session nahi mila.")
            return lines.joinToString("\n")
        }
        lines.add("Sessions: ${o.totalSessions} · Messages: ${o.totalMessages} · Tool calls: ${o.totalToolCalls}")
        lines.add(
            "Tokens: ${o.totalTokens} (in ${o.totalInputTokens}, out ${o.totalOutputTokens}, " +
                "cache read ${o.totalCacheReadTokens})"
        )
        lines.add("Lagbhag kharch: ${formatEstCost(o.estimatedCost)} (asal: ${formatEstCost(o.actualCost)})")
        lines.add("Avg: ${"%.1f".format(o.avgMessagesPerSession)} msgs/session, ${"%.0f".format(o.avgTokensPerSession)} tokens/session")
        if (report.models.isNotEmpty()) {
            lines.add("— Models —")
            for (m in report.models.take(5)) {
                lines.add("${shortModel(m.model)}: ${m.sessions} sessions, ${m.totalTokens} tokens, ${formatEstCost(m.cost)}")
            }
        }
        if (report.tools.isNotEmpty()) {
            lines.add("— Tools —")
            for (t in report.tools.take(10)) lines.add("${t.toolName}: ${t.count}")
        }
        if (report.skills.isNotEmpty()) {
            lines.add("— Skills —")
            for (s in report.skills.take(10)) {
                lines.add("${s.skill}: ${s.viewCount} views, ${s.manageCount} manages")
            }
        }
        report.activity?.let { a ->
            lines.add("Sabse busy din: ${a.busiestDay.first} (${a.busiestDay.second}) · " +
                "sabse busy ghanta: ${a.busiestHour.first}:00 (${a.busiestHour.second})")
            lines.add("Active din: ${a.activeDays} · sabse lambi streak: ${a.maxStreak} din")
        }
        if (report.topSessions.isNotEmpty()) {
            lines.add("— Top sessions —")
            for (t in report.topSessions) lines.add("${t.label}: ${t.value} (${t.sessionId}, ${t.date})")
        }
        return lines.joinToString("\n")
    }
}
