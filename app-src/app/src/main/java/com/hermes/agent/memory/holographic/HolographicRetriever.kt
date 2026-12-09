package com.hermes.agent.memory.holographic

import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

/** Score ke saath fact (asal retriever ke dict + 'score' ka roop). */
class ScoredFact(
    val record: FactRecord,
    val score: Double,
    /** Sirf FTS-search natijo me hota hai (asal 'fts_rank', [0, 1] me). */
    val ftsRank: Double? = null
)

/** contradict ka ek joda (asal dict ka roop; scores 3 decimal tak goal). */
data class Contradiction(
    val factA: FactRecord,
    val factB: FactRecord,
    val entityOverlap: Double,
    val contentSimilarity: Double,
    val contradictionScore: Double,
    val sharedEntities: List<String>
)

/**
 * Hybrid khoj — FTS5 ummeedvaar, Jaccard + HRR se dobara-kram,
 * trust se taul, chahe toh samay ke saath kshay (temporal decay).
 *
 * Asal roop: `plugins/memory/holographic/retrieval.py` ka
 * `FactRetriever`. Python me HRR wala hissa numpy par tha —
 * numpy na ho toh bhaar FTS/Jaccard par chala jata tha aur
 * probe/related/reason FTS par gir jate the, contradict khaali
 * deta tha. Yaha HRR shudh Kotlin me hai ([Hrr]), isliye saari
 * compositional khoj asal (numpy wale) roop me chalti hai.
 */
class HolographicRetriever(
    private val store: HolographicStore,
    private val temporalDecayHalfLifeDays: Int = 0,
    private val ftsWeight: Double = 0.4,
    private val jaccardWeight: Double = 0.3,
    private val hrrWeight: Double = 0.3,
    private val hrrDim: Int = 1024
) {

    private fun atom(word: String): DoubleArray = Hrr.encodeAtom(word, hrrDim)

    private fun phases(blob: ByteArray): DoubleArray = Hrr.bytesToPhases(blob, hrrDim)

    /**
     * FTS5 ummeedvaar (limit*3) → Jaccard + HRR dobara-kram →
     * trust taul → chahe toh temporal decay 0.5^(umr_din /
     * half_life). Natije 'score' ke utarte kram me.
     */
    fun search(
        query: String,
        category: String? = null,
        minTrust: Double = 0.3,
        limit: Int = 10
    ): List<ScoredFact> {
        val candidates = ftsCandidates(query, category, minTrust, limit * 3)
        val queryTokens = tokenize(query)
        // Query vector loop se bahar — pehle vector wale candidate
        // par banta hai, taaki bina-vector store par kharcha na ho.
        var queryVec: DoubleArray? = null
        val scored = ArrayList<ScoredFact>(candidates.size)
        for ((record, ftsRank) in candidates) {
            val jaccard = jaccardSimilarity(
                queryTokens,
                tokenize(record.content) + tokenize(record.tags)
            )
            var hrrSim = 0.5 // tatasth (neutral)
            val blob = record.hrrVector
            if (hrrWeight > 0 && blob != null) {
                val factVec = phases(blob)
                if (queryVec == null) queryVec = Hrr.encodeText(query, hrrDim)
                hrrSim = shift(Hrr.similarity(queryVec!!, factVec))
            }
            val relevance = ftsWeight * ftsRank + jaccardWeight * jaccard + hrrWeight * hrrSim
            var score = relevance * record.trustScore
            if (temporalDecayHalfLifeDays > 0) {
                score *= temporalDecay(record.updatedAt ?: record.createdAt)
            }
            scored += ScoredFact(record, score, ftsRank)
        }
        scored.sortByDescending { it.score }
        return scored.take(limit)
    }

    /** Vector rows ko simFn se rank karo; vector hi na hon toh FTS search par giro. */
    private fun vectorQuery(
        fallback: String,
        category: String?,
        limit: Int,
        simFn: (FactRecord, DoubleArray) -> Double
    ): List<ScoredFact> {
        val rows = store.vectorRows(category)
        return if (rows.isNotEmpty()) {
            rankByVector(rows, limit, simFn)
        } else {
            search(fallback, category = category, limit = limit)
        }
    }

    /** Har row ka score = shift(sim) * trust, utarte kram me. */
    private fun rankByVector(
        rows: List<FactRecord>,
        limit: Int,
        simFn: (FactRecord, DoubleArray) -> Double
    ): List<ScoredFact> {
        val scored = ArrayList<ScoredFact>(rows.size)
        for (record in rows) {
            val blob = record.hrrVector ?: continue
            val sim = simFn(record, phases(blob))
            scored += ScoredFact(record, shift(sim) * record.trustScore)
        }
        scored.sortByDescending { it.score }
        return scored.take(limit)
    }

    /**
     * Compositional entity khoj: category bank (ya har fact
     * vector) se bind(entity, ROLE_ENTITY) unbind karke woh
     * facts jinme entity sanrachnaatmak role me hai. Keyword
     * khoj NAHI hai.
     */
    fun probe(entity: String, category: String? = null, limit: Int = 10): List<ScoredFact> {
        val probeKey = Hrr.bind(atom(entity.lowercase()), atom(Hrr.ROLE_ENTITY))
        if (category != null) {
            val bankBlob = store.bankVector(category)
            if (bankBlob != null) {
                val extracted = Hrr.unbind(phases(bankBlob), probeKey)
                return rankByVector(store.vectorRows(category), limit) { _, factVec ->
                    Hrr.similarity(extracted, factVec)
                }
            }
        }
        val roleContent = atom(Hrr.ROLE_CONTENT)
        return vectorQuery(entity, category, limit) { fact, factVec ->
            Hrr.similarity(
                Hrr.unbind(factVec, probeKey),
                Hrr.bind(Hrr.encodeText(fact.content, hrrDim), roleContent)
            )
        }
    }

    /**
     * Entity se sanrachnaatmak roop se jude facts (saajha
     * sandarbh) — sirf entity KE BAARE me wale nahi, jaise probe.
     */
    fun related(entity: String, category: String? = null, limit: Int = 10): List<ScoredFact> {
        val entityVec = atom(entity.lowercase()) // sirf atom, role-bound nahi: KOI bhi sanrachnaatmak match
        val roles = listOf(atom(Hrr.ROLE_ENTITY), atom(Hrr.ROLE_CONTENT))
        return vectorQuery(entity, category, limit) { _, factVec ->
            var best = Double.NEGATIVE_INFINITY
            for (role in roles) {
                val sim = Hrr.similarity(Hrr.unbind(factVec, entityVec), role)
                if (sim > best) best = sim
            }
            best
        }
    }

    /**
     * Kai-entity compositional khoj (vector-space JOIN): woh
     * facts jaha SAARI entities sanrachnaatmak role me hain
     * (AND ka bhaav min se).
     */
    fun reason(entities: List<String>, category: String? = null, limit: Int = 10): List<ScoredFact> {
        if (entities.isEmpty()) {
            return search("", category = category, limit = limit)
        }
        val roleEntity = atom(Hrr.ROLE_ENTITY)
        val roleContent = atom(Hrr.ROLE_CONTENT)
        val probeKeys = entities.map { entity -> Hrr.bind(atom(entity.lowercase()), roleEntity) }
        return vectorQuery(entities.joinToString(" "), category, limit) { _, factVec ->
            var best = Double.POSITIVE_INFINITY
            for (probeKey in probeKeys) {
                val sim = Hrr.similarity(Hrr.unbind(factVec, probeKey), roleContent)
                if (sim < best) best = sim
            }
            best
        }
    }

    /**
     * Entities saajha karne wale (ek hi vishay) par content me
     * alag daawa karne wale fact jode. O(n²) raksha: 500 se
     * zyada par sirf sabse taaza-updated facts tulte hain.
     */
    fun contradict(
        category: String? = null,
        threshold: Double = 0.3,
        limit: Int = 10
    ): List<Contradiction> {
        var rows = store.vectorRows(category)
        if (rows.size < 2) return emptyList()
        if (rows.size > 500) {
            rows = rows
                .sortedByDescending { it.updatedAt ?: it.createdAt ?: "" }
                .take(500)
        }
        // (record, chhote-akshar entity naam, phase vector)
        val facts = rows.map { record ->
            val entityNames = store.entityNamesForFact(record.factId)
                .map { name -> name.lowercase() }
                .toSet()
            Triple(record, entityNames, phases(record.hrrVector!!))
        }
        val contradictions = ArrayList<Contradiction>()
        for (i in facts.indices) {
            val (f1, ents1, vec1) = facts[i]
            for (j in i + 1 until facts.size) {
                val (f2, ents2, vec2) = facts[j]
                if (ents1.isEmpty() || ents2.isEmpty()) continue
                val shared = ents1.intersect(ents2)
                val entityOverlap = shared.size.toDouble() / ents1.union(ents2).size
                if (entityOverlap < 0.3) continue // itna saajha vishay nahi ki virodh ho
                val contentSim = Hrr.similarity(vec1, vec2)
                val contradictionScore = entityOverlap * (1.0 - shift(contentSim))
                if (contradictionScore >= threshold) {
                    contradictions += Contradiction(
                        factA = f1,
                        factB = f2,
                        entityOverlap = round3(entityOverlap),
                        contentSimilarity = round3(contentSim),
                        contradictionScore = round3(contradictionScore),
                        sharedEntities = shared.sorted()
                    )
                }
            }
        }
        contradictions.sortByDescending { it.contradictionScore }
        return contradictions.take(limit)
    }

    /**
     * Raw FTS5 MATCH ummeedvaar, rank [0, 1] me badla hua
     * ('fts_rank'). MATCH ki gadbad par khaali (asal bhi yahi
     * karta hai — kharab query par SQL error nahi, shunya natija).
     */
    private fun ftsCandidates(
        query: String,
        category: String?,
        minTrust: Double,
        limit: Int
    ): List<Pair<FactRecord, Double>> {
        val raw = try {
            store.ftsMatchRows(sanitizeFtsQuery(query), category, minTrust, limit)
        } catch (e: Exception) {
            return emptyList()
        }
        if (raw.isEmpty()) return emptyList()
        var maxRank = 1e-6 // 1e-6 ka farsh — shunya se bhaag na ho
        for ((_, rankRaw) in raw) {
            val a = abs(rankRaw)
            if (a > maxRank) maxRank = a
        }
        return raw.map { (record, rankRaw) -> record to abs(rankRaw) / maxRank }
    }

    /** 0.5^(umr_din / half_life); band/missing/unparseable/bhavishya par 1.0. */
    private fun temporalDecay(timestamp: String?): Double {
        if (temporalDecayHalfLifeDays == 0 || timestamp == null) return 1.0
        return try {
            val ts = parseTimestamp(timestamp) ?: return 1.0
            val ageDays = (System.currentTimeMillis() / 1000.0 - ts) / 86400.0
            if (ageDays < 0) 1.0 else 0.5.pow(ageDays / temporalDecayHalfLifeDays)
        } catch (e: Exception) {
            1.0
        }
    }

    /** SQLite CURRENT_TIMESTAMP ("yyyy-MM-dd HH:mm:ss", UTC) ya ISO roop -> epoch seconds. */
    private fun parseTimestamp(value: String): Double? {
        val trimmed = value.trim()
        return try {
            val parsed = LocalDateTime.parse(trimmed.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            parsed.toEpochSecond(ZoneOffset.UTC).toDouble()
        } catch (e: Exception) {
            try {
                val parsed = LocalDateTime.parse(trimmed, SQLITE_TIMESTAMP_FORMAT)
                parsed.toEpochSecond(ZoneOffset.UTC).toDouble()
            } catch (e2: Exception) {
                null
            }
        }
    }

    companion object {
        private val SQLITE_TIMESTAMP_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        /** Cosine similarity [-1, 1] -> [0, 1] (asal _shift). */
        fun shift(sim: Double): Double = (sim + 1.0) / 2.0

        /** Python ke round(x, 3) ka saada roop (aadha-upar; asal banker's rounding se tuchh farak sambhav). */
        fun round3(value: Double): Double = (value * 1000.0).roundToLong() / 1000.0

        /** Jaccard gunank: |A ∩ B| / |A ∪ B|; dono me se ek khaali ho toh 0. */
        fun jaccardSimilarity(setA: Set<String>, setB: Set<String>): Double {
            if (setA.isEmpty() || setB.isEmpty()) return 0.0
            return setA.intersect(setB).size.toDouble() / setA.union(setB).size
        }

        /** Tokenize: chhote akshar, whitespace par baant, aas-paas ke viraam-chinh hatao (stemming nahi). */
        fun tokenize(text: String?): Set<String> {
            if (text.isNullOrEmpty()) return emptySet()
            val out = LinkedHashSet<String>()
            for (word in text.lowercase().split(Regex("\\s+"))) {
                val token = word.trim(*TOKENIZE_PUNCT)
                if (token.isNotEmpty()) out += token
            }
            return out
        }

        /**
         * Prakratik query -> FTS5-surakshit OR abhivyakti:
         * stopwords aur <2-akshar tokens girte hain, FTS5
         * operator akshar saaf hote hain, har bacha token
         * phrase-quote hota hai. Kuch na bache toh asal query
         * wapas (shunya natija, SQL error nahi).
         */
        fun sanitizeFtsQuery(query: String): String {
            if (query.isEmpty()) return ""
            val tokens = ArrayList<String>()
            for (raw in query.lowercase().split(Regex("\\s+"))) {
                var token = raw.trim(*TOKENIZE_PUNCT)
                for (op in FTS_OPERATOR_CHARS) token = token.replace(op.toString(), "")
                if (token.length >= 2 && token !in FTS_STOPWORDS) tokens += "\"$token\""
            }
            return if (tokens.isEmpty()) query else tokens.joinToString(" OR ")
        }

        /** Retrieval _PUNCT — tokenize/sanitize dono ke strip akshar. */
        private val TOKENIZE_PUNCT = charArrayOf(
            '.', ',', ';', ':', '!', '?', '"', '\'', '(', ')', '[', ']', '{', '}', '#', '@', '<', '>'
        )

        /** FTS5 operator akshar (asal _FTS_OPERATORS: " ( ) * ^ : - + aur quote). */
        private val FTS_OPERATOR_CHARS = charArrayOf('"', '(', ')', '*', '^', ':', '-', '+')

        /** FTS OR-expansion se pehle girne wale stopwords (asal _FTS_STOPWORDS, hu-ba-hu). */
        private val FTS_STOPWORDS: Set<String> = """
            a about above after again all am an and any are as at be because been before being between both but by can could
            did do does doing don down during each few for from further had has have having he her here hers herself him himself
            his how i if in into is it its itself just me more most my myself no nor not now of off on once only or other our
            ours ourselves out over own same she should so some such than that the their theirs them themselves then there these
            they this those through to too under until up very was we were what when where which while who whom why will with
            would you your yours yourself yourselves
        """.trimIndent().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
    }
}
