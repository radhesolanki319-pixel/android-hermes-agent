package com.hermes.agent.agent

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Learning graph ka render-model (PARITY_LIST §1).
 *
 * Asal roop: `agent/learning_graph_render.py` — desktop starmap
 * ke data ko terminal timeline me badalne wala hissa. Us file ke
 * **shudh data wale hisse** yaha hu-ba-hu hain: recency
 * (compute_recency / recency_ink), category rang (golden-angle
 * hue), tareekh buckets + bucket rows (TUI jin par chalti hai),
 * legend, axis labels, aur summary lines. Ek Android UI screen
 * (starmap ka Android roop) seedha inhi ko khaegi — jaise TUI
 * asal buckets/legend/summary ko khati hai।
 *
 * Farak (Android ke hisaab se, jaan-boojh kar): asal ka
 * **text-grid** (`render_graph` ke style-run rows — terminal ke
 * liye [text, style, alpha, hex] tukde) yaha NAHI hai. Terminal
 * ki cell-painting Android par koi cheez nahi hai; UI apne
 * canvas par buckets + labels + rangon se wahi timeline
 * banayegi. Isi liye `render_frames` (terminal animation ke
 * pre-rendered frames) bhi nahi hai — reveal animation UI
 * apne samay par karegi, recency har node ke liye yahi se
 * milti hai।
 */
object LearningGraphRender {

    /** time-axis ka LEAD_IN — sabse purana node recency 0 se thoda aage। */
    const val LEAD_IN = 0.06

    // constants.ts AGE_GRADIENT — purana shaant, naya chamkeela।
    const val AGE_OLD_INK = 0.42
    const val AGE_MID_INK = 0.74
    const val AGE_NEW_INK = 0.95
    const val AGE_MID = 0.52

    // Style keys — UI inhe apne rangon se jodti hai।
    const val STYLE_BG = "bg"
    const val STYLE_SKILL = "skill"
    const val STYLE_MEMORY = "memory"
    const val STYLE_LABEL = "label"
    const val STYLE_DIM = "dim"

    // NODE_SHAPE — skill = gol, memory = heera।
    const val SKILL_GLYPH = "●"
    const val MEMORY_GLYPH = "◆"

    private val LABEL_KEYS = "123456789abc".map { it.toString() }

    private val DATE_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
    private val DAY_LABEL_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
    private val MONTH_LABEL_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH)
    private val YEAR_LABEL_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy", Locale.ENGLISH)

    private fun clamp(v: Double, lo: Double, hi: Double): Double =
        if (v < lo) lo else min(v, hi)

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t

    private fun smoothstep(p: Double): Double {
        val t = clamp(p, 0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    private fun leadIn(ratio: Double): Double = LEAD_IN + (1 - LEAD_IN) * ratio

    private fun isMemory(node: LearningGraphNode): Boolean = node.kind == "memory"

    private fun nodeTs(node: LearningGraphNode): Double? = node.timestamp?.toDouble()

    // ------------------------------------------------------------------
    // Recency — asal compute_recency / recency_ink
    // ------------------------------------------------------------------

    data class Recency(
        /** node id → recency ratio (0..1, LEAD_IN se shuru)। */
        val rec: Map<String, Double>,
        /** Timestamps me asal phailav hai ya nahi। */
        val timed: Boolean,
        val minTs: Double?,
        val maxTs: Double?
    )

    /**
     * Har node ki recency — asal `compute_recency`। Samay ka
     * phailav na ho toh kram-sthiti (ordinal) se har node ko
     * alag recency milti hai।
     */
    fun computeRecency(nodes: List<LearningGraphNode>): Recency {
        val known = nodes.mapNotNull { nodeTs(it) }
        val minTs = known.minOrNull()
        val maxTs = known.maxOrNull()
        val timed = known.isNotEmpty() && minTs != null && maxTs != null && maxTs > minTs
        val ordered = nodes.sortedWith(
            compareBy<LearningGraphNode> { nodeTs(it) ?: Double.POSITIVE_INFINITY }.thenBy { it.id }
        )
        val last = max(ordered.size - 1, 1)
        val ordRatio = HashMap<String, Double>()
        for ((i, node) in ordered.withIndex()) {
            ordRatio[node.id] = if (ordered.size > 1) i.toDouble() / last else 0.0
        }
        val rec = LinkedHashMap<String, Double>()
        for (node in nodes) {
            val ts = nodeTs(node)
            val ratio = if (timed && ts != null && minTs != null && maxTs != null) {
                (ts - minTs) / (maxTs - minTs)
            } else {
                ordRatio[node.id] ?: 0.0
            }
            rec[node.id] = leadIn(clamp(ratio, 0.0, 1.0))
        }
        return Recency(rec = rec, timed = timed, minTs = minTs, maxTs = maxTs)
    }

    /** Umr → syahi ki chamak — asal `recency_ink` (geometry.ts ka port)। */
    fun recencyInk(rec: Double): Double {
        val t = clamp(rec, 0.0, 1.0)
        return if (t <= AGE_MID) {
            lerp(AGE_OLD_INK, AGE_MID_INK, smoothstep(t / AGE_MID))
        } else {
            lerp(AGE_MID_INK, AGE_NEW_INK, smoothstep((t - AGE_MID) / (1 - AGE_MID)))
        }
    }

    /** "9 Dec 2026" — asal `format_date` (na ho toh "unknown")। */
    fun formatDate(tsSec: Long?): String {
        if (tsSec == null || tsSec == 0L) return "unknown"
        return try {
            DATE_FORMAT.format(Instant.ofEpochSecond(tsSec).atZone(ZoneOffset.UTC))
        } catch (e: Exception) {
            "unknown"
        }
    }

    // ------------------------------------------------------------------
    // Rang — asal category_color_map (golden-angle hue)
    // ------------------------------------------------------------------

    private fun hexToRgb(s: String): Triple<Int, Int, Int> {
        var t = s.trim().removePrefix("#")
        if (t.length == 3) t = t.map { "$it$it" }.joinToString("")
        return try {
            Triple(
                t.substring(0, 2).toInt(16),
                t.substring(2, 4).toInt(16),
                t.substring(4, 6).toInt(16)
            )
        } catch (e: Exception) {
            Triple(255, 215, 0)
        }
    }

    private fun rgbToHex(r: Int, g: Int, b: Int): String =
        "#%02X%02X%02X".format(
            clamp(r.toDouble(), 0.0, 255.0).toInt(),
            clamp(g.toDouble(), 0.0, 255.0).toInt(),
            clamp(b.toDouble(), 0.0, 255.0).toInt()
        )

    private fun mixRgb(
        a: Triple<Int, Int, Int>,
        b: Triple<Int, Int, Int>,
        t: Double
    ): Triple<Int, Int, Int> {
        val k = clamp(t, 0.0, 1.0)
        return Triple(
            Math.round(lerp(a.first.toDouble(), b.first.toDouble(), k)).toInt(),
            Math.round(lerp(a.second.toDouble(), b.second.toDouble(), k)).toInt(),
            Math.round(lerp(a.third.toDouble(), b.third.toDouble(), k)).toInt()
        )
    }

    private fun rgbToHsl(c: Triple<Int, Int, Int>): Triple<Double, Double, Double> {
        val r = c.first / 255.0
        val g = c.second / 255.0
        val b = c.third / 255.0
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val light = (mx + mn) / 2
        val d = mx - mn
        if (d == 0.0) return Triple(0.0, 0.0, light)
        val s = if (light > 0.5) d / (2 - mx - mn) else d / (mx + mn)
        val h = when (mx) {
            r -> (g - b) / d + (if (g < b) 6 else 0)
            g -> (b - r) / d + 2
            else -> (r - g) / d + 4
        }
        return Triple(h * 60, s, light)
    }

    /**
     * Theme rang se poori palette — asal `derive_palette`
     * (color.ts ka port): memory "clickable" primary ink,
     * skill uska muted purak rang।
     */
    fun derivePalette(primaryHex: String, dark: Boolean = true): Map<String, String> {
        val primary = hexToRgb(primaryHex)
        val base = if (dark) Triple(255, 255, 255) else Triple(0, 0, 0)
        val bg = if (dark) Triple(8, 8, 12) else Triple(250, 250, 250)
        val (h, s, light) = rgbToHsl(primary)
        val memory = mixRgb(primary, base, if (dark) 0.12 else 0.18)
        val skillBase = hslToRgb(h + 165, max(s, 0.5), clamp(light, 0.5, 0.7))
        val skill = mixRgb(skillBase, bg, 0.45)
        val label = mixRgb(base, bg, 0.35)
        val dim = mixRgb(base, bg, 0.7)
        return linkedMapOf(
            "primary" to primaryHex,
            "memory" to rgbToHex(memory.first, memory.second, memory.third),
            "skill" to rgbToHex(skill.first, skill.second, skill.third),
            "label" to rgbToHex(label.first, label.second, label.third),
            "dim" to rgbToHex(dim.first, dim.second, dim.third),
            "bg" to rgbToHex(bg.first, bg.second, bg.third)
        )
    }

    private fun hslToRgb(h: Double, s: Double, light: Double): Triple<Int, Int, Int> {
        val hue = ((h % 360) + 360) % 360
        val c = (1 - abs(2 * light - 1)) * s
        val x = c * (1 - abs(((hue / 60) % 2) - 1))
        val m = light - c / 2
        val (r, g, b) = when (min((hue / 60).toInt(), 5)) {
            0 -> Triple(c, x, 0.0)
            1 -> Triple(x, c, 0.0)
            2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c)
            4 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        return Triple(
            Math.round((r + m) * 255).toInt(),
            Math.round((g + m) * 255).toInt(),
            Math.round((b + m) * 255).toInt()
        )
    }

    private fun categoryCounts(payload: LearningGraphPayload): List<Pair<String, Int>> {
        val fromClusters = payload.clusters
            .filter { it.category != "memory" }
            .map { it.category to it.count }
        if (fromClusters.isNotEmpty()) return fromClusters
        val counts = LinkedHashMap<String, Int>()
        for (node in payload.nodes) {
            if (!isMemory(node)) {
                val cat = node.category.ifEmpty { "skill" }
                counts[cat] = (counts[cat] ?: 0) + 1
            }
        }
        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }
    }

    /**
     * Har skill category ka pakka rang — asal
     * `category_color_map` (golden-angle 137.508° se hue,
     * isiliye padosi categories ke rang kabhi takrate nahi)।
     */
    fun categoryColorMap(payload: LearningGraphPayload): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((i, pair) in categoryCounts(payload).withIndex()) {
            val (r, g, b) = hslToRgb((i * 137.508) % 360, 0.55, 0.62)
            out[pair.first] = rgbToHex(r, g, b)
        }
        return out
    }

    /** Category legend — asal `category_legend`। */
    fun categoryLegend(payload: LearningGraphPayload, limit: Int = 4): List<LegendEntry> {
        val cmap = categoryColorMap(payload)
        val cats = categoryCounts(payload)
        val out = ArrayList<LegendEntry>()
        for ((cat, count) in cats.take(limit)) {
            out += LegendEntry(SKILL_GLYPH, cmap[cat] ?: "", "$cat ($count)", STYLE_SKILL)
        }
        if (cats.size > limit) {
            out += LegendEntry("·", "", "+${cats.size - limit}", STYLE_DIM)
        }
        return out
    }

    // ------------------------------------------------------------------
    // Node card / legend / axis / summary — asal ke wahi hisse
    // ------------------------------------------------------------------

    data class LegendEntry(
        val glyph: String,
        val color: String,
        val label: String,
        val style: String
    )

    data class NodeCard(
        val glyph: String,
        val label: String,
        val meta: String,
        val style: String
    )

    /** Label rows aur bucket tree ke liye sajha card — asal `_node_card`। */
    fun nodeCard(node: LearningGraphNode): NodeCard {
        val mem = isMemory(node)
        val rawLabel = node.label.ifBlank { node.id }.ifBlank { "unknown" }.trim()
        val date = formatDate(node.timestamp)
        val meta = if (mem) {
            val kindLabel = if (node.memorySource == "profile") "profile memory" else "memory"
            "$kindLabel · $date"
        } else {
            val parts = ArrayList<String>()
            parts += node.category.ifEmpty { "skill" }
            parts += date
            if (node.useCount > 0) parts += "x${node.useCount}"
            if (node.pinned) parts += "pinned"
            parts.joinToString(" · ")
        }
        return NodeCard(
            glyph = if (mem) MEMORY_GLYPH else SKILL_GLYPH,
            label = if (rawLabel.length <= 26) rawLabel else rawLabel.take(23).trimEnd() + "…",
            meta = meta,
            style = if (mem) STYLE_MEMORY else STYLE_SKILL
        )
    }

    /** Kaun sa node marker/label ka haqdaar hai — asal `_node_score`। */
    fun nodeScore(node: LearningGraphNode, rec: Double): Double {
        return if (isMemory(node)) {
            3.5 + rec
        } else {
            rec * 2 + sqrt(max(0, node.useCount).toDouble()) + (if (node.pinned) 2.0 else 0.0)
        }
    }

    /** Upar ki legend — asal `build_legend`। */
    fun buildLegend(payload: LearningGraphPayload): List<LegendEntry> {
        val memories = payload.nodes.count { isMemory(it) }
        return listOf(
            LegendEntry(SKILL_GLYPH, "", "skills (${payload.nodes.size - memories})", STYLE_SKILL),
            LegendEntry(MEMORY_GLYPH, "", "memories ($memories)", STYLE_MEMORY)
        )
    }

    data class AxisLabels(val start: String, val end: String)

    /** Samay-ashi ke kinare — asal `axis_labels`। */
    fun axisLabels(payload: LearningGraphPayload): AxisLabels {
        val rec = computeRecency(payload.nodes)
        return if (rec.timed) {
            AxisLabels(
                formatDate(rec.minTs?.toLong()),
                formatDate(rec.maxTs?.toLong())
            )
        } else {
            AxisLabels("oldest", "now")
        }
    }

    /** Do-line saar — asal `build_summary` (peak day ke saath)। */
    fun buildSummary(payload: LearningGraphPayload): List<String> {
        val stats = payload.stats
        val learned = stats.learnedSkills
        val lines = ArrayList<String>()
        lines += "$learned learned skills · ${stats.memoryNodes} memories · ${stats.relatedEdges} skill links"
        val extra = ArrayList<String>()
        if (stats.memorySkillEdges > 0) extra += "${stats.memorySkillEdges} memory↔skill links"
        peakDay(payload)?.let { extra += it }
        if (extra.isNotEmpty()) lines += extra.joinToString(" · ")
        return lines
    }

    private fun peakDay(payload: LearningGraphPayload): String? {
        val counts = LinkedHashMap<List<Int>, Int>()
        val labels = HashMap<List<Int>, String>()
        for (node in payload.nodes) {
            val ts = node.timestamp ?: continue
            val date = Instant.ofEpochSecond(ts).atZone(ZoneOffset.UTC).toLocalDate()
            val key = listOf(date.year, date.monthValue, date.dayOfMonth)
            counts[key] = (counts[key] ?: 0) + 1
            labels[key] = DAY_LABEL_FORMAT.format(date)
        }
        if (counts.isEmpty()) return null
        val best = counts.entries.maxByOrNull { it.value } ?: return null
        return "busiest day ${labels[best.key]} · ${best.value} learned"
    }

    // ------------------------------------------------------------------
    // Timeline buckets — asal _build_chart_buckets + _bucket_rows
    // ------------------------------------------------------------------

    data class BucketNodeRow(
        val id: String,
        val glyph: String,
        val label: String,
        val fullLabel: String,
        val meta: String,
        val body: String,
        val style: String
    )

    data class BucketRow(
        val index: Int,
        val label: String,
        val date: String,
        val skills: Int,
        val memories: Int,
        val total: Int,
        val category: String?,
        val color: String?,
        val nodes: List<BucketNodeRow>
    )

    private class ChartBucket(val label: String, val ts: Double) {
        var rec: Double = 1.0
        val nodes: MutableList<LearningGraphNode> = ArrayList()

        val memories: Int get() = nodes.count { isMemory(it) }
        val skills: Int get() = nodes.size - memories
        val total: Int get() = nodes.size

        /** Is hisse ki pramukh skill category — asal `ChartBucket.category`। */
        fun category(): String? {
            val counts = LinkedHashMap<String, Int>()
            for (node in nodes) {
                if (!isMemory(node)) {
                    val cat = node.category.ifEmpty { "skill" }
                    counts[cat] = (counts[cat] ?: 0) + 1
                }
            }
            return counts.entries.maxByOrNull { it.value }?.key
        }
    }

    /** Period keys ki sankhya-kram tulna — asal Python ke tuple sort jaisi। */
    private fun comparePeriodKeys(a: List<Int>, b: List<Int>): Int {
        val n = min(a.size, b.size)
        for (i in 0 until n) {
            if (a[i] != b[i]) return if (a[i] < b[i]) -1 else 1
        }
        return a.size.compareTo(b.size)
    }

    private fun periodOf(tsSec: Double, granularity: String): Pair<List<Int>, String> {
        val date: LocalDate = Instant.ofEpochSecond(tsSec.toLong())
            .atZone(ZoneOffset.UTC).toLocalDate()
        return when (granularity) {
            "day" -> listOf(date.year, date.monthValue, date.dayOfMonth) to
                DAY_LABEL_FORMAT.format(date)
            "month" -> listOf(date.year, date.monthValue) to
                MONTH_LABEL_FORMAT.format(date)
            else -> listOf(date.year) to YEAR_LABEL_FORMAT.format(date)
        }
    }

    private fun fillEvenBins(
        buckets: List<ChartBucket>,
        nodes: List<LearningGraphNode>,
        rec: Recency
    ) {
        for (node in nodes) {
            val ratio = rec.rec[node.id] ?: 0.0
            val idx = clamp(floor(ratio * buckets.size), 0.0, (buckets.size - 1).toDouble()).toInt()
            buckets[idx].nodes += node
        }
    }

    private fun buildChartBuckets(
        nodes: List<LearningGraphNode>,
        rec: Recency,
        maxRows: Int
    ): List<ChartBucket> {
        if (nodes.isEmpty()) return emptyList()
        if (!rec.timed) {
            val buckets = (0 until min(maxRows, nodes.size)).map { i ->
                ChartBucket("#${i + 1}", i.toDouble())
            }
            val sorted = nodes.sortedBy { rec.rec[it.id] ?: 0.0 }
            fillEvenBins(buckets, sorted, rec)
            return buckets
        }

        var chosen: List<ChartBucket>? = null
        for (granularity in listOf("day", "month", "year")) {
            val groups = LinkedHashMap<List<Int>, ChartBucket>()
            for (node in nodes) {
                val ts = nodeTs(node) ?: continue
                val (key, label) = periodOf(ts, granularity)
                groups.getOrPut(key) { ChartBucket(label, ts) }.nodes += node
            }
            if (groups.size <= maxRows || (granularity == "day" && groups.size <= 32)) {
                chosen = groups.entries
                    .sortedWith(Comparator { a, b -> comparePeriodKeys(a.key, b.key) })
                    .map { it.value }
                break
            }
        }

        val minTs = rec.minTs
        val maxTs = rec.maxTs
        val finalBuckets: List<ChartBucket> = chosen ?: run {
            // Saal wale buckets bhi overflow — barabar samay-hisse (asal fallback)।
            val nBins = max(1, maxRows)
            val bins = ArrayList<ChartBucket>()
            for (i in 0 until nBins) {
                val ts = if (minTs != null && maxTs != null) {
                    minTs + (i.toDouble() / max(1, nBins - 1)) * (maxTs - minTs)
                } else {
                    i.toDouble()
                }
                bins += ChartBucket(formatDate(ts.toLong()), ts)
            }
            fillEvenBins(bins, nodes, rec)
            bins
        }

        val span = if (minTs != null && maxTs != null && maxTs > minTs) maxTs - minTs else 0.0
        for (bucket in finalBuckets) {
            bucket.rec = if (span > 0 && minTs != null) leadIn((bucket.ts - minTs) / span) else 1.0
        }
        return finalBuckets
    }

    /**
     * Timeline ke bucket rows — asal `_bucket_rows`। Har row:
     * samay-hissa, uske nodes (purane → naye kram me), pramukh
     * category aur uska rang. UI ki tree/list yahi chalti hai।
     */
    fun buildBuckets(payload: LearningGraphPayload, maxRows: Int = 13): List<BucketRow> {
        val nodes = payload.nodes
        if (nodes.isEmpty()) return emptyList()
        val rec = computeRecency(nodes)
        val buckets = buildChartBuckets(nodes, rec, maxRows)
        val cmap = categoryColorMap(payload)
        val memoryLookup = HashMap<String, LearningMemoryCardData>()
        for ((idx, card) in payload.memory.withIndex()) {
            memoryLookup[LearningGraph.memoryNodeId(card.source, idx, card.fingerprint)] = card
        }

        fun nodeRow(node: LearningGraphNode): BucketNodeRow {
            val card = nodeCard(node)
            val memory = memoryLookup[node.id]
            return BucketNodeRow(
                id = node.id,
                glyph = card.glyph,
                label = card.label,
                fullLabel = node.label.ifBlank { node.id }.ifBlank { "unknown" }.trim(),
                meta = card.meta,
                body = memory?.body ?: "",
                style = card.style
            )
        }

        return buckets.mapIndexed { idx, bucket ->
            val cat = bucket.category()
            BucketRow(
                index = idx,
                label = bucket.label,
                date = formatDate(bucket.ts.toLong()),
                skills = bucket.skills,
                memories = bucket.memories,
                total = bucket.total,
                category = cat,
                color = if (cat != null) cmap[cat] else null,
                nodes = bucket.nodes
                    .sortedBy { nodeTs(it) ?: bucket.ts }
                    .map { nodeRow(it) }
            )
        }
    }

    /** Marker ke liye sabse yogya node (har bucket se ek) — asal ke label chunav ka data roop। */
    fun labelCandidates(
        payload: LearningGraphPayload,
        maxRows: Int = 13,
        limit: Int = 6
    ): List<Pair<String, NodeCard>> {
        val rec = computeRecency(payload.nodes)
        val buckets = buildChartBuckets(payload.nodes, rec, maxRows)
        val out = ArrayList<Pair<String, NodeCard>>()
        for (bucket in buckets) {
            if (bucket.nodes.isEmpty() || out.size >= limit) continue
            val best = bucket.nodes.maxByOrNull {
                nodeScore(it, rec.rec[it.id] ?: 0.0)
            } ?: continue
            out += LABEL_KEYS[out.size] to nodeCard(best)
        }
        return out
    }

    /** Ek bucket ki bar lambaiyaan (skill/memory hisse) — asal `_bar_lengths`। */
    fun barLengths(
        bucket: BucketRow,
        maxTotal: Int,
        barWidth: Int
    ): Triple<Int, Int, Int> {
        val barLen = if (bucket.total > 0) {
            max(1, Math.round(bucket.total.toDouble() / maxTotal * barWidth).toInt())
        } else {
            0
        }
        var skillLen = if (bucket.skills > 0) {
            max(1, Math.round(bucket.skills.toDouble() / bucket.total * barLen).toInt())
        } else {
            0
        }
        if (bucket.memories > 0 && skillLen == barLen && barLen > 1) {
            skillLen = barLen - 1
        }
        return Triple(barLen, skillLen, barLen - skillLen)
    }
}
