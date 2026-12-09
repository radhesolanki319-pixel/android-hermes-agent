package com.hermes.agent.agent

import com.hermes.agent.memory.MemoryStore
import com.hermes.agent.memory.MemoryTarget
import com.hermes.agent.skills.SkillFrontmatterParser
import com.hermes.agent.skills.SkillUsageRecord
import com.hermes.agent.skills.SkillUsageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Learning graph — seekhne ka naksha (PARITY_LIST §1).
 *
 * Asal roop: `agent/learning_graph.py` ka `build_learning_graph()` —
 * "learning made visible": user asal me samay ke saath kya seekhta
 * hai, usi ka graph. Do tarah ke nodes:
 *  - **Skill nodes** — base wali nahi, seekhi hui / profile skills
 *    jin par asal learning-signal hai (agent ne banayi, user ne
 *    /learn se sikhayi, ya asal me istemal hui). Links declared
 *    `related_skills` se bante hain.
 *  - **Memory nodes** — `MEMORY.md` / `USER.md` ki har entry ek
 *    card; memory→skill links shabd-overlap (lexical) se bante
 *    hain (naam ka hit 6 guna bhaari).
 *
 * Payload ki shakal asal dict hu-ba-hu hai (nodes / edges /
 * clusters / memory / stats, wahi key-naam), taaki aage ki UI
 * screen (desktop starmap ka Android roop) seedha ise kha sake.
 * Render ke hisse (recency, buckets, legend, summary) alag file
 * `LearningGraphRender.kt` me hain; node edit/delete
 * `LearningMutations.kt` me (asal `learning_mutations.py`)।
 *
 * Farak (Android ke hisaab se, jaan-boojh kar):
 * - Roots: asal `base` (repo ki bundled skills) + `profile`
 *   (hermes home). Android par bundled seed (§7) abhi nahi aaya,
 *   isiliye [baseSkillsRoot] default null hai — sirf profile root
 *   scan hota hai; seed aane par wahi parameter base root dega,
 *   aur base skills graph se bahar rahengi (asal bhi rakhta hai)।
 * - External mounts (`skills.external_dirs`) Android par nahi
 *   hain, isiliye `source = "external"` abhi kabhi nahi banta;
 *   `hasLearningSignal` ki external-wali rok phir bhi hu-ba-hu
 *   rakhi hai.
 * - Category: frontmatter na ho toh rasta-hissa (asal
 *   `parts[-3]`); skill seedha root ke neeche ho toh asal waha
 *   root ka naam de deta hai, yaha SkillManager ki tarah
 *   "general" — root-naam koi category nahi hoti।
 * - `related_skills` Android ke frontmatter parser se
 *   `metadata.hermes.related_skills` se aata hai; asal
 *   `_fm_field` top-level key bhi padhta hai. Hermes ki asal
 *   skills related_skills metadata.hermes ke neeche hi rakhti
 *   hain, isiliye farak asal data par nahi padta।
 * - Memory cards MemoryStore ki files se seedha bante hain —
 *   wahi parser-niyam (delimeter par baantna, trim, dedupe) jo
 *   MemoryStore.loadFromDisk lagata hai, taaki card ki
 *   fingerprint mutations wali taraf se hu-ba-hu mile (asal ki
 *   sabse naazuk shart yahi hai — `memory_fingerprint` dekho)।
 * - Usage `.usage.json` se aata hai (SkillUsageStore) — asal
 *   `tools.skill_usage.load_usage()` ka Android roop।
 */

/** Ek skill node — asal `SkillNode` dataclass hu-ba-hu। */
data class LearningSkillNode(
    val name: String,
    val category: String,
    val source: String = "profile",
    val timestampSec: Long? = null,
    val useCount: Int = 0,
    val state: String = "active",
    val createdBy: String? = null,
    val pinned: Boolean = false,
    val related: List<String> = emptyList()
)

/** Ek memory card — asal `_memory_cards()` ki ek entry। */
data class LearningMemoryCard(
    val source: String,
    val timestampSec: Long?,
    val title: String,
    val body: String,
    val fingerprint: String
) {
    /** Is card ka graph node id — combined list me iski jagah ke saath। */
    fun nodeId(index: Int): String = LearningGraph.memoryNodeId(source, index, fingerprint)
}

@Serializable
data class LearningGraphNode(
    val id: String,
    val label: String,
    val kind: String,
    val timestamp: Long? = null,
    val category: String,
    val memorySource: String? = null,
    val useCount: Int = 0,
    val state: String = "active",
    val createdBy: String? = null,
    val pinned: Boolean = false
)

@Serializable
data class LearningGraphEdge(
    val source: String,
    val target: String
)

@Serializable
data class LearningCluster(
    val category: String,
    val count: Int
)

@Serializable
data class LearningMemoryCardData(
    val source: String,
    val timestamp: Long? = null,
    val title: String,
    val body: String,
    val fingerprint: String
)

@Serializable
data class LearningTopCategory(
    val category: String,
    val count: Int
)

/** Payload ka `stats` hissa — asal dict ke wahi key-naam। */
@Serializable
data class LearningGraphStats(
    val nodes: Int,
    @SerialName("related_edges") val relatedEdges: Int,
    @SerialName("edges_per_node") val edgesPerNode: Double,
    @SerialName("linked_nodes") val linkedNodes: Int,
    @SerialName("isolated_pct") val isolatedPct: Double,
    val categories: Int,
    @SerialName("agent_created") val agentCreated: Int,
    val used: Int,
    @SerialName("top_categories") val topCategories: List<LearningTopCategory>,
    @SerialName("memory_nodes") val memoryNodes: Int,
    @SerialName("memory_skill_edges") val memorySkillEdges: Int,
    @SerialName("learned_skills") val learnedSkills: Int
)

/** Poora payload — asal `build_learning_graph()` ka return dict। */
@Serializable
data class LearningGraphPayload(
    val nodes: List<LearningGraphNode>,
    val edges: List<LearningGraphEdge>,
    val clusters: List<LearningCluster>,
    val memory: List<LearningMemoryCardData>,
    val stats: LearningGraphStats
) {
    /** JSON roop — app ke Json niyam (null keys gayab, asal dict jaisa)। */
    fun toJson(): String = PAYLOAD_JSON.encodeToString(this)

    companion object {
        private val PAYLOAD_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            prettyPrint = true
        }
    }
}

class LearningGraph(
    private val skillsRoot: File,
    private val baseSkillsRoot: File? = null,
    private val usageStore: SkillUsageStore,
    /** Memory files ka folder — MemoryStore wahi rakhta hai; mutations maujudgi yahi se jaanchti hain। */
    val memoryDir: File
) {

    /** Scan ka andar ka natija — node ke saath uski SKILL.md file। */
    private data class ScannedSkill(val node: LearningSkillNode, val file: File)

    /** (source label, root) — asal ke roots, base pehle। */
    private fun roots(): List<Pair<String, File>> {
        val out = ArrayList<Pair<String, File>>()
        if (baseSkillsRoot != null) out += "base" to baseSkillsRoot
        out += "profile" to skillsRoot
        return out
    }

    // ------------------------------------------------------------------
    // Skill nodes / edges / stats — asal build_skill_nodes wagera
    // ------------------------------------------------------------------

    /** Saare skill nodes (naam → node), pehli copy jeet-ti hai — asal `build_skill_nodes`। */
    suspend fun buildSkillNodes(): Map<String, LearningSkillNode> {
        val usage = usageStore.loadUsage()
        return withContext(Dispatchers.IO) {
            scanSkills(usage).mapValues { it.value.node }
        }
    }

    private fun scanSkills(
        usage: Map<String, SkillUsageRecord>
    ): LinkedHashMap<String, ScannedSkill> {
        val nodes = LinkedHashMap<String, ScannedSkill>()
        for ((source, root) in roots()) {
            for (skillMd in collectSkillFiles(root)) {
                val head = readHead(skillMd) ?: continue
                val fm = try {
                    SkillFrontmatterParser.parse(head)
                } catch (e: Exception) {
                    continue
                }
                val name = fm.name?.trim()?.takeIf { it.isNotEmpty() }
                    ?: skillMd.parentFile?.name?.trim()?.takeIf { it.isNotEmpty() }
                    ?: continue
                if (name in nodes) continue
                val rec = usage[name]
                val usageTs = if (rec == null) {
                    null
                } else {
                    // Asal _USAGE_TS_KEYS ka kram: last_activity_at
                    // record me store nahi hota (woh computed hai),
                    // isiliye pehla asal ummeedvaar last_used_at hai।
                    listOf(rec.lastUsedAt, rec.lastViewedAt, rec.lastPatchedAt, rec.createdAt)
                        .firstNotNullOfOrNull { toIntTs(it) }
                }
                val node = LearningSkillNode(
                    name = name,
                    category = categoryOf(fm.category, root, skillMd),
                    source = source,
                    timestampSec = usageTs?.takeIf { it != 0L }
                        ?: (skillMd.lastModified() / 1000).takeIf { skillMd.lastModified() > 0 },
                    useCount = rec?.useCount?.takeIf { it > 0 } ?: 0,
                    state = rec?.state?.takeIf { it.isNotBlank() } ?: "active",
                    createdBy = rec?.createdBy,
                    pinned = rec?.pinned ?: false,
                    related = fm.relatedSkills
                )
                nodes[name] = ScannedSkill(node, skillMd)
            }
        }
        return nodes
    }

    /** Ek skill ki SKILL.md file — mutations ke liye; na mile toh null। */
    suspend fun findSkillFile(skillName: String): File? = withContext(Dispatchers.IO) {
        scanSkills(emptyMap())[skillName]?.file
    }

    /** Ek skill ka folder (SKILL.md ka parent) — archive ke liye। */
    suspend fun findSkillDir(skillName: String): File? =
        findSkillFile(skillName)?.parentFile

    private fun collectSkillFiles(root: File): List<File> {
        if (!root.isDirectory) return emptyList()
        val found = ArrayList<File>()
        root.walkTopDown()
            .onEnter { dir ->
                val rel = try {
                    dir.relativeTo(root).path
                } catch (e: Exception) {
                    ""
                }
                val segments = if (rel.isEmpty()) emptyList() else rel.split(File.separator)
                segments.none { it in SKIP_PARTS }
            }
            .forEach { file ->
                if (file.isFile && file.name == SKILL_FILE) found += file
            }
        return found.sortedBy { it.absolutePath }
    }

    /** SKILL.md ka sirf pehla hissa — asal pehle 4000 akshar padhta hai (BOM hata kar)। */
    private fun readHead(file: File): String? {
        return try {
            file.readText(Charsets.UTF_8).removePrefix("\uFEFF").take(HEAD_CHARS)
        } catch (e: Exception) {
            null
        }
    }

    private fun categoryOf(fmCategory: String?, root: File, skillMd: File): String {
        if (!fmCategory.isNullOrBlank()) return fmCategory
        val rel = try {
            skillMd.relativeTo(root).path
        } catch (e: Exception) {
            skillMd.name
        }
        val segments = rel.split(File.separator)
        // Asal parts[-3]: <category>/<skill>/SKILL.md → category;
        // usse gehri nesting me skill se do upar wala hissa।
        return if (segments.size >= 3) segments[segments.size - 3] else DEFAULT_CATEGORY
    }

    /** Undirected related_skills edges — dono kinare maujud hon tabhi, dedupe — asal `build_edges`। */
    fun buildEdges(nodes: Map<String, LearningSkillNode>): List<Pair<String, String>> {
        val seen = LinkedHashSet<Pair<String, String>>()
        for (node in nodes.values) {
            for (target in node.related) {
                if (target in nodes && target != node.name) {
                    seen += if (node.name < target) node.name to target else target to node.name
                }
            }
        }
        return seen.toList()
    }

    // ------------------------------------------------------------------
    // Memory cards / edges — asal _memory_cards wagera
    // ------------------------------------------------------------------

    /**
     * Ek memory file ke chunks — MemoryStore ke parser-niyam
     * (delimiter par baantna, trim, khaali chhodna, dedupe)।
     * Mutations bhi yahi padhti hain, taaki fingerprint dono
     * taraf ek hi text ka bane।
     */
    fun memoryChunks(target: MemoryTarget): List<String> {
        val file = File(memoryDir, target.fileName)
        if (!file.exists()) return emptyList()
        val raw = try {
            file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        } catch (e: Exception) {
            return emptyList()
        }
        return raw.split(MemoryStore.ENTRY_DELIMITER)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /** MEMORY.md pehle, phir USER.md — har entry ek card — asal `_memory_cards`। */
    fun memoryCards(): List<LearningMemoryCard> {
        val cards = ArrayList<LearningMemoryCard>()
        for ((target, source) in listOf(MemoryTarget.MEMORY to "memory", MemoryTarget.USER to "profile")) {
            val file = File(memoryDir, target.fileName)
            if (!file.exists()) continue
            val fileTs = (file.lastModified() / 1000).takeIf { file.lastModified() > 0 }
            for ((chunkIdx, chunk) in memoryChunks(target).withIndex()) {
                val first = chunk.lineSequence().firstOrNull().orEmpty()
                    .trim().trimStart('#', ' ').trim()
                cards += LearningMemoryCard(
                    source = source,
                    timestampSec = fileTs?.let { it + chunkIdx },
                    title = if (first.length > TITLE_MAX_CHARS) first.take(TITLE_MAX_CHARS) + "…" else first,
                    body = chunk.take(BODY_MAX_CHARS),
                    fingerprint = memoryFingerprint(chunk)
                )
            }
        }
        return cards
    }

    /** Top-4 shabd-overlap wali skills har card ke liye (naam hit = 6) — asal `_memory_skill_edges`। */
    fun memorySkillEdges(
        memoryCards: List<LearningMemoryCard>,
        skills: List<LearningSkillNode>
    ): List<Pair<String, String>> {
        val edges = ArrayList<Pair<String, String>>()
        val skillMeta = skills.map { Triple(it.name, tokenize(it.name), it.name.lowercase()) }
        for ((idx, card) in memoryCards.withIndex()) {
            val text = "${card.title}\n${card.body}".lowercase()
            val textTokens = tokenize(text)
            val scored = skillMeta.mapNotNull { (name, tokens, nameLower) ->
                val score = (if (nameLower in text) 6 else 0) + (tokens intersect textTokens).size
                if (score > 0) score to name else null
            }.sortedWith(compareByDescending<Pair<Int, String>> { it.first }.thenBy { it.second })
            for ((_, name) in scored.take(MEMORY_SKILL_EDGE_LIMIT)) {
                edges += card.nodeId(idx) to name
            }
        }
        return edges
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()

    // ------------------------------------------------------------------
    // Poora graph — asal build_learning_graph()
    // ------------------------------------------------------------------

    /** Graph-worthy: agent ne banayi, /learn se aayi, ya asal me istemal hui — asal `_has_learning_signal`। */
    fun hasLearningSignal(node: LearningSkillNode): Boolean =
        node.source != "external" &&
            (node.createdBy == "agent" || node.createdBy == "learn" || node.useCount > 0)

    /** Poora payload — seekhe hue skill nodes + memory cards + edges + stats। */
    suspend fun buildLearningGraph(): LearningGraphPayload {
        val allNodes = buildSkillNodes()
        val learned = LinkedHashMap<String, LearningSkillNode>()
        for ((name, node) in allNodes) {
            if (node.source != "base" && hasLearningSignal(node)) learned[name] = node
        }
        val skillEdges = buildEdges(learned)
        val cards = memoryCards()
        val memoryEdges = memorySkillEdges(cards, learned.values.toList())

        val clusters = LinkedHashMap<String, Int>()
        for (node in learned.values) {
            clusters[node.category] = (clusters[node.category] ?: 0) + 1
        }
        if (cards.isNotEmpty()) clusters["memory"] = cards.size
        val clusterList = clusters.entries
            .sortedByDescending { it.value }
            .map { LearningCluster(it.key, it.value) }

        val graphNodes = ArrayList<LearningGraphNode>()
        for (node in learned.values) {
            graphNodes += LearningGraphNode(
                id = node.name,
                label = node.name,
                kind = "skill",
                timestamp = node.timestampSec,
                category = node.category,
                useCount = node.useCount,
                state = node.state,
                createdBy = node.createdBy,
                pinned = node.pinned
            )
        }
        for ((i, card) in cards.withIndex()) {
            graphNodes += LearningGraphNode(
                id = card.nodeId(i),
                label = card.title,
                kind = "memory",
                timestamp = card.timestampSec,
                category = "memory",
                memorySource = card.source,
                useCount = 0,
                state = "active",
                createdBy = "memory",
                pinned = false
            )
        }

        val graphEdges = (skillEdges + memoryEdges).map { LearningGraphEdge(it.first, it.second) }
        val stats = densityStats(learned, skillEdges).copy(
            memoryNodes = cards.size,
            memorySkillEdges = memoryEdges.size,
            learnedSkills = learned.size
        )
        return LearningGraphPayload(
            nodes = graphNodes,
            edges = graphEdges,
            clusters = clusterList,
            memory = cards.map {
                LearningMemoryCardData(it.source, it.timestampSec, it.title, it.body, it.fingerprint)
            },
            stats = stats
        )
    }

    /** Asal `density_stats` — memory wale hisse yaha shunya, buildLearningGraph bharta hai। */
    private fun densityStats(
        nodes: Map<String, LearningSkillNode>,
        edges: List<Pair<String, String>>
    ): LearningGraphStats {
        val linked = HashSet<String>()
        for ((a, b) in edges) {
            linked += a
            linked += b
        }
        val cats = LinkedHashMap<String, Int>()
        for (node in nodes.values) {
            cats[node.category] = (cats[node.category] ?: 0) + 1
        }
        val n = if (nodes.isEmpty()) 1 else nodes.size
        return LearningGraphStats(
            nodes = nodes.size,
            relatedEdges = edges.size,
            edgesPerNode = roundTo(edges.size.toDouble() / n, 3),
            linkedNodes = linked.size,
            isolatedPct = roundTo(100.0 * (n - linked.size) / n, 1),
            categories = cats.size,
            agentCreated = nodes.values.count { it.createdBy == "agent" },
            used = nodes.values.count { it.useCount > 0 },
            topCategories = cats.entries
                .sortedByDescending { it.value }
                .take(TOP_CATEGORIES_LIMIT)
                .map { LearningTopCategory(it.key, it.value) },
            memoryNodes = 0,
            memorySkillEdges = 0,
            learnedSkills = 0
        )
    }

    companion object {
        const val SKILL_FILE = "SKILL.md"
        const val DEFAULT_CATEGORY = "general"
        const val HEAD_CHARS = 4000
        const val TITLE_MAX_CHARS = 80
        const val BODY_MAX_CHARS = 1200
        const val MEMORY_SKILL_EDGE_LIMIT = 4
        const val TOP_CATEGORIES_LIMIT = 8

        /** Scan se bahar wale hisse — asal `_SKIP_PARTS`। */
        private val SKIP_PARTS = setOf(".archive", ".hub", ".locks", "node_modules", ".git")

        /**
         * Ek memory entry ke TEXT ka chhota pakka digest — asal
         * `memory_fingerprint` (sha256 ke pehle 12 hex akshar)।
         * Journey card apne text se pehchana jata hai, jagah se
         * nahi: beech me koi entry hate toh bhi fingerprint wahi
         * entry dikhata hai jo user ne dekhi thi।
         */
        fun memoryFingerprint(entry: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(entry.trim().toByteArray(Charsets.UTF_8))
            val hex = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                hex.append(HEX_CHARS[v shr 4]).append(HEX_CHARS[v and 0x0F])
            }
            return hex.toString().take(12)
        }

        /** `memory:<source>:<index>:<fingerprint>` — asal `memory_node_id`। */
        fun memoryNodeId(source: String, index: Int, fingerprint: String): String =
            "memory:$source:$index:$fingerprint"

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        /**
         * Epoch seconds — number, numeric string, ya ISO
         * timestamp se; na bane toh null. Asal `_to_int_ts`।
         */
        fun toIntTs(value: String?): Long? {
            val s = value?.trim().orEmpty()
            if (s.isEmpty()) return null
            s.toLongOrNull()?.let { return it }
            s.toDoubleOrNull()?.let { return it.toLong() }
            return try {
                Instant.parse(s).epochSecond
            } catch (e: Exception) {
                try {
                    OffsetDateTime.parse(s).toEpochSecond()
                } catch (e2: Exception) {
                    try {
                        LocalDateTime.parse(s).toEpochSecond(ZoneOffset.UTC)
                    } catch (e3: Exception) {
                        null
                    }
                }
            }
        }

        private fun roundTo(value: Double, places: Int): Double {
            var factor = 1.0
            repeat(places) { factor *= 10 }
            return Math.round(value * factor) / factor
        }
    }
}
